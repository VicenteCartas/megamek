#version 450
layout(location = 0) out vec4 fragColor;
// EFFECT_COVER
// Copyright (C) 2026 The MegaMek Team. SPDX-License-Identifier: GPL-3.0-or-later
// LIGHT_MODEL
layout(location=0) flat in vec4 volume[7];
layout(input_attachment_index=0, set=0, binding=0) uniform subpassInput u_depth;
layout(set=0, binding=1) uniform sampler2D u_noise;
layout(push_constant) uniform Ray { layout(offset=64) mat4 u_pixelToWorld; };
#define u_centerRadius volume[0]
#define u_effect volume[1]
#define u_axis volume[2]
#define u_look volume[3]
#define u_wind volume[4].xyz
#define u_stretch volume[4].w
#define u_light volume[5].xyz
#define u_sun volume[6].xyz

// The periodic, two-channel 3D lookup the board's clouds and hex fires use: one filtered fetch per octave.
float noise(vec3 p) {
    vec3 cell = floor(p), f = fract(p);
    f = f * f * (3.0 - 2.0 * f);
    vec2 uv = cell.xy + vec2(37.0, 17.0) * cell.z + f.xy;
    vec2 pair = textureLod(u_noise, (uv + 0.5) / 256.0, 0.0).rg;
    return mix(pair.x, pair.y, f.z);
}

float turbulence(vec3 p) {
    return noise(p) * 0.57 + noise(p * 2.03 + 13.7) * 0.29 + noise(p * 4.11 + 31.3) * 0.14;
}

// Density and local fuel share the same advected field. Without fine, the billows alone: the short light
// rays' density, one fetch a sample.
vec2 medium(vec3 p, bool fine) {
    float age = u_effect.x;
    float radius = length(p);
    if (radius >= 1.0) return vec2(0.0);
    vec3 flow = p * 3.2 + vec3(u_effect.w, u_effect.w * 0.7, -age * 2.2);
    // Upward advection and radial roll break up the silhouette without crawling over the proxy's triangles.
    flow.xy += vec2(sin(p.z * 3.0 + age * 4.0), cos(p.z * 3.0 - age * 3.0)) * 0.45;
    flow.z += sin(length(p.xy) * 5.0 - age * 4.0) * 0.4;
    flow.xy -= u_wind.xy * u_wind.z * age * 1.5;
    float billow = noise(flow);
    vec3 shape = p;
    // A thrown spike narrows toward its leading tip, so a crown of them reads as jagged rather than as round lobes.
    float along = dot(p, u_axis.xyz);
    float taper = 1.6 * min(u_axis.w, 1.0) * max(along, 0.0);
    shape += (p - u_axis.xyz * along) * taper;
    shape.xy *= 1.0 + age * (0.18 - p.z * 0.32);
    float outline = length(shape) + (0.5 - billow) * 0.5;
    // Outside whatever the detail could still add: empty, for three fetches less.
    if (outline >= 0.97) return vec2(0.0);
    float detail = fine ? turbulence(flow * 2.1 + billow * 1.7) : 0.5;
    float edge = outline + (0.5 - detail) * 0.18;
    float body = (1.0 - smoothstep(0.62, 0.88, edge)) * (1.0 - smoothstep(0.9, 1.0, radius));
    float density = body * mix(0.35, 1.25, smoothstep(0.25, 0.75, detail));
    float fuel = clamp(0.95 - radius * 0.65 + (detail - 0.5) * 1.8 + (billow - 0.5) * 0.5, 0.0, 1.0);
    return vec2(density, fuel);
}

// Inverse of the proxy's downwind stretch: ray, opaque depth and lighting stay in the same volume space.
vec3 volumeVector(vec3 v) {
    v.xy -= u_wind.xy * dot(v.xy, u_wind.xy) * (u_stretch / (1.0 + u_stretch));
    v -= u_axis.xyz * dot(v, u_axis.xyz) * (u_axis.w / (1.0 + u_axis.w));
    return v;
}

void main() {
    float depth = subpassLoad(u_depth).r;
    vec4 nearPoint = u_pixelToWorld * vec4(gl_FragCoord.xy, 1.0, 1.0);
    vec4 surface = u_pixelToWorld * vec4(gl_FragCoord.xy, depth, 1.0);
    vec3 nearWorld = nearPoint.xyz / nearPoint.w;
    vec3 worldRay = surface.xyz / surface.w - nearWorld;
    vec3 ray = volumeVector(worldRay);
    float sceneDistance = length(ray) / u_centerRadius.w;
    if (sceneDistance <= 0.00001) discard;
    float opticalScale = length(worldRay) / length(ray);
    // Reconstruct both camera types from the actual viewport, starting at the near clipping plane.
    vec3 direction = normalize(ray);
    vec3 origin = volumeVector(nearWorld - u_centerRadius.xyz) / u_centerRadius.w;
    float b = dot(origin, direction);
    // From the point of the ray next to the centre: the eye may be thousands of a small volume's radii away, and the
    // difference of two such squares leaves stripes.
    vec3 nearest = origin - direction * b;
    float discriminant = 1.0 - dot(nearest, nearest);
    if (discriminant <= 0.0) discard;
    float root = sqrt(discriminant);
    float nearT = max(0.0, -b - root), farT = min(-b + root, sceneDistance);
    if (farT <= nearT) discard;

    float jitter = mix(0.25, 0.75, fract(52.9829189 * fract(dot(gl_FragCoord.xy + u_effect.w, vec2(0.06711056, 0.00583715)))));
    float ember = u_look.y * 0.28;
    float cooling = u_effect.y * (1.0 - smoothstep(0.12 + ember, 0.68 + ember, u_effect.x));
    float soot = max(u_look.x, 0.0), pale = max(-u_look.x, 0.0);
    vec3 litSmoke = mix(mix(mix(toLinear(vec3(0.44, 0.43, 0.41)), toLinear(vec3(0.17, 0.16, 0.155)), soot),
                            1.5 * toLinear(vec3(0.97, 0.93, 0.86)), pale), toLinear(vec3(0.4, 0.32, 0.23)), u_look.z);
    // Dust lights its own shade: light scattered inside the cloud keeps it pale where smoke goes dark. In the sun it
    // is brighter than the ground it rose from.
    vec3 shadedSmoke = mix(mix(mix(toLinear(vec3(0.065, 0.07, 0.08)), toLinear(vec3(0.025, 0.024, 0.025)), soot),
                               toLinear(vec3(0.76, 0.76, 0.8)), pale), toLinear(mix(vec3(0.08, 0.06, 0.045), vec3(0.5, 0.4, 0.3), pale * u_look.z)), u_look.z);
    float transmission = 1.0;
    vec3 radiance = vec3(0.0);
    // A step of about a tenth of the radius: a ray through the middle takes all of them, one through the rim few.
    const int STEPS = 20;
    int steps = clamp(int(ceil((farT - nearT) * 10.0)), 4, STEPS);
    float stepSize = (farT - nearT) / float(steps);
    vec3 sun = normalize(volumeVector(u_sun));
    for (int i = 0; i < STEPS; i++) {
        if (i >= steps) break;
        vec3 p = origin + direction * (nearT + (float(i) + jitter) * stepSize);
        vec2 mediumSample = medium(p, true);
        // Dissipation reduces optical density, exposing gaps between billows before they vanish.
        float absorption = 1.0 - exp(-mediumSample.x * stepSize * opticalScale * 6.0 * u_effect.z);
        if (absorption > 0.0001) {
            // Two short light samples provide local self-shadowing without a second long ray march.
            float shadow = exp(-(medium(p + sun * 0.18, false).x + medium(p + sun * 0.4, false).x) * mix(1.7, 1.0, pale) * u_effect.z);
            vec3 smoke = mix(shadedSmoke, litSmoke, shadow) * u_light;
            float heat = cooling * mediumSample.y;
            // Decode palette stops, then apply linear emission strength independently of their colour.
            vec3 fire = mix(toLinear(vec3(0.7, 0.018, 0.001)),
                  1.55 * toLinear(vec3(1.0, 0.38 / 1.55, 0.012 / 1.55)), smoothstep(0.08, 0.5, heat));
            fire = mix(fire, 2.1 * toLinear(vec3(1.0, 1.65 / 2.1, 0.7 / 2.1)), smoothstep(0.5, 0.95, heat));
            smoke += toLinear(vec3(0.22, 0.045, 0.006)) * cooling * mediumSample.y;
            vec3 source = mix(smoke, fire, smoothstep(0.08, 0.5, heat));
            radiance += transmission * absorption * source;
            transmission *= 1.0 - absorption;
        }
        if (transmission < 0.02) break;
    }
    // Premultiplied output preserves both dark smoke absorption and emissive fire.
    fragColor = vec4(radiance, 1.0 - transmission);
    cover = hides(fragColor.rgb, fragColor.a);
}
