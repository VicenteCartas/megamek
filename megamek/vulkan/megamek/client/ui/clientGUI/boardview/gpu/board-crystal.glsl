// Copyright (C) 2026 The MegaMek Team. SPDX-License-Identifier: GPL-3.0-or-later
vec3 rubyIncident(vec3 position, vec3 ray, float roughness) {
    vec3 L = normalize(-u_light[2].xyz);
    vec3 incoming = sunlightAt(position);
    vec3 ground = groundBounce(incoming, L);
    float optical = max(.12, roughness);
    vec3 sky = environmentRadiance(ray, optical, ground, u_illumination[1].rgb);
    vec3 ambient = shelteredSky(position, ray, ground, sky);
    // The environment excludes the solar disk. Evaluate its filtered lobe only on escaping rays.
    float variance = 2.0 * optical * optical * optical * optical + .0093 * .0093 / 16.0;
    float lobe = .5 / variance * exp((dot(ray, L) - 1.0) / variance);
    if (lobe < .0001) { return ambient; }
    vec4 p = vec4(position, 1.0);
    vec3 clip = vec3(dot(u_light[0], p), dot(u_light[1], p), dot(u_light[2], p));
    return ambient + incoming * (lobe * mix(1.0, visibilityAt(clip, 1.0), u_illumination[0].w));
}

// The crystal is faceted. Reflect a narrow polished bevel at a real edge, including edges within a triangle.
// Filter in world units so the bevel fades into its footprint at distance.
vec3 crystalPolish(vec3 normal, vec3 face, float pixel, out float gap) {
    gap = 0.0;
    float radius = .095 * u_boardScale.z;
    if (pixel > radius * 10.0) { return normal; }
    mat3 frame = transpose(crystalVolume());
    int count = (int(surface.y) & 31) + 1;
    gap = radius + pixel;
    vec3 adjacent = face;
    for (int i = 0; i < count; i++) {
        vec4 plane = rubyPlane(i);
        vec3 outer = frame * plane.xyz;
        float cosine = dot(face, outer);
        float squared = dot(outer, outer);
        float width2 = squared - cosine * cosine;
        float d = max(0.0, plane.w - dot(plane.xyz, crystalLocal)) * inversesqrt(max(width2, 1e-20));
        bool closer = width2 > .0009 * squared && d < gap;
        adjacent = closer ? outer : adjacent;
        gap = closer ? d : gap;
    }
    float share = radius / (radius + pixel);
    share *= 1.0 - smoothstep(0.0, radius + pixel, gap);
    share *= 1.0 - smoothstep(radius * 5.0, radius * 10.0, pixel);
    return normalize(normal + share * normalize(adjacent));
}

// Approximate single scattering halfway along the refracted segment. A ray from that point toward the
// sun locates the illuminated facet. The shared pigment attenuates both legs of the light path.
vec3 rubyInclusions(vec3 pigment, vec3 local, vec3 worldPoint, vec3 inward, float lengthInside,
      mat3 volume, int count, float scale) {
    vec3 L = normalize(-u_light[2].xyz);
    vec3 ray = volume * L;
    float toSun = 1e20;
    for (int i = 0; i < count; i++) {
        vec4 plane = rubyPlane(i);
        float along = dot(plane.xyz, ray);
        float distance = (plane.w - dot(local, plane.xyz)) / max(1e-6, along);
        toSun = min(toSun, along > 1e-6 ? distance : 1e20);
    }
    if (toSun > 1e19) { return vec3(0.0); }
    toSun = max(0.0, toSun);
    vec3 entry = worldPoint + toSun * L;
    vec4 p = vec4(entry, 1.0);
    vec3 clip = vec3(dot(u_light[0], p), dot(u_light[1], p), dot(u_light[2], p));
    vec3 source = sunlightAt(entry) * mix(1.0, visibilityAt(clip, 1.0), u_illumination[0].w);
    vec3 absorption = pow(clamp(pigment, vec3(.001), vec3(.95)), vec3(max(.10, (toSun + .5 * lengthInside) * scale)));
    float phase = .84 / pow(1.16 - .8 * dot(inward, L), 1.5);
    float scatter = 1.0 - exp(-1.5 * lengthInside * scale);
    return source * absorption * (phase * scatter);
}

// What light meets inside the stone. Growth lines run up the shard, and flecks of healed cracks lie on flat ragged sheets,
// each at its own depth, so both shift behind the facets as the view turns.
vec3 crystalAxis() {
    vec3 axis = cross(rubyPlane(1).xyz, rubyPlane(2).xyz);
    return normalize(axis);
}

// Most cracks sit where the shard grew out of the rock.
float rubyRoot(vec3 position) {
    vec4 foot = rubyPlane(0);
    return exp(-max(0.0, foot.w - dot(foot.xyz, position)) / 22.0);
}

float rubyGrowth(vec3 position, vec3 face, vec3 axis) {
    float across = dot(position, normalize(cross(axis, face) + 1e-5)), along = dot(position, axis);
    float line = textureLod(u_surfaceNoise, rainNoiseAt(vec2(across / 14.0, along / 260.0)), 0.0).r;
    return smoothstep(.30, .72, line);
}

vec3 rubyFlecks(vec3 from, vec3 ray, float inside, float scale, float pixel, vec3 axis) {
    vec3 side = normalize(cross(axis, vec3(.31, .87, .39))), front = cross(axis, side);
    vec3 glow = vec3(0.0);
    float near = 1.0 - smoothstep(.35, 1.6, pixel);
    for (int i = 0; near > 0.0 && i < 3; i++) {
        float turn = .5 + 1.05 * float(i);
        vec3 sheet = cos(turn) * side + sin(turn) * front, flank = cross(axis, sheet);
        float at = dot(from, sheet) / 8.0 + .37 * float(i), along = dot(ray, sheet) / 8.0;
        float next = along > 0.0 ? floor(at) + 1.0 : ceil(at) - 1.0;
        float distance = (next - at) / (abs(along) < 1e-4 ? 1e-4 : along);
        if (distance > inside || distance < 0.0) { continue; }
        vec3 p = from + ray * distance;
        vec2 uv = vec2(dot(p, flank), dot(p, axis) * .55) + 13.7 * next;
        float cloud = textureLod(u_surfaceNoise, rainNoiseAt(uv / 60.0), 0.0).g;
        float grain = textureLod(u_surfaceNoise, rainNoiseAt(uv.yx / 28.0), 0.0).r;
        float fleck = smoothstep(0.73, 0.8, grain) * smoothstep(.45, .75, cloud + .3 * rubyRoot(p) - .1);
        glow += fleck * mix(vec3(.90, .035, .015), vec3(1.0, .20, .05), smoothstep(.6, 1.0, fleck) * cloud) * exp(-1.6 * distance * scale);
    }
    return near * glow;
}

// RUBY_TRANSPORT

vec3 crystalTransport(vec3 pigment, vec3 normal, vec3 view, float roughness, float pixel) {
    mat3 volume = crystalVolume();
    int facets = (int(surface.y) & 31) + 1;
    float scale = CRYSTAL_WIDTH / (18.0 * u_boardScale.x);
    vec3 inward = volume * refract(-view, normal, 1.0 / 1.76);
    float inside = 1e20;
    vec3 back = vec3(0.0);
    for (int i = 0; i < facets; i++) {
        vec4 plane = rubyPlane(i);
        float along = dot(plane.xyz, inward);
        float distance = (plane.w - dot(plane.xyz, crystalLocal)) / max(1e-6, along);
        if (along > 1e-6 && distance < inside) { inside = distance; back = plane.xyz; }
    }
    vec3 axis = crystalAxis();
    float growth = mix(0.2, 1.0, mix(.45, rubyGrowth(crystalLocal + inward * inside, back, axis), 1.0 - smoothstep(.12, .5, pixel)));
    vec3 middle = crystalLocal + .5 * inside * inward;
    float lit = smoothstep(.40, .70, textureLod(u_surfaceNoise, rainNoiseAt(vec2(dot(middle, axis) * .5, middle.x + middle.y) / 150.0), 0.0).g
          + .35 * rubyRoot(middle) - .1);
    vec3 light = u_illumination[1].rgb + .5 * sunlightAt(world);
    // Clouded growth close under the skin sends the sky's light straight back. It keeps a shard red in the shade, and
    // when the view runs down its length, where no light from behind gets through.
    float down = dot(normalize(volume * view), axis);
    vec3 clouded = 1.7 * u_illumination[1].rgb * pigment * (.4 + .6 * down * down) * (.6 + .4 * lit);
    return clouded + 0.95 * growth * rubyTransport(pigment, normal, view, roughness, world, crystalLocal, volume, facets, 3.6 * mix(1.5, .45, lit) * scale)
          + 0.65 * light * rubyFlecks(crystalLocal, inward, inside, scale, pixel, axis);
}
