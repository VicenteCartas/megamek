#version 450
// Copyright (C) 2026 The MegaMek Team. SPDX-License-Identifier: GPL-3.0-or-later
// The volumes were marched for every second pixel of every second row of this image. A pixel between those takes the curve
// through them where they agree. The march takes the pixels discarded here.
layout(constant_id=0) const int stride = 1;
layout(location=0) out vec4 fragColor;
// EFFECT_COVER
layout(location=0) flat in float radius;
layout(set=0, binding=2) uniform sampler2D u_scene;
// Both started from the scene's colours. The volumes covered them in the first with their own colour, in the second with white.
layout(set=1, binding=0) uniform sampler2D u_sparse;
layout(set=1, binding=1) uniform sampler2D u_white;
layout(push_constant) uniform Ray { layout(offset=64) mat4 u_pixelToWorld; };
// What the volumes add, without the ground behind them, as far as the scene's format could hold both.
vec4 marched(ivec2 at) {
    at = clamp(at, ivec2(0), textureSize(u_sparse, 0) - 1);
    vec4 there = texelFetch(u_sparse, at, 0);
    return vec4(max(there.rgb - (texelFetch(u_white, at, 0).rgb - there.a), vec3(0.0)), there.a);
}
// As the display shows it, before a black ground.
vec4 shown(vec4 value) { return vec4(sqrt(value.rgb + 0.0015), value.a); }
vec3 worldAt(vec2 at, float depth) {
    vec4 p = u_pixelToWorld * vec4(at, depth, 1.0);
    return p.xyz / p.w;
}
void main() {
    ivec2 pixel = ivec2(gl_FragCoord.xy), odd = pixel & 1, edge = textureSize(u_scene, 0) - 1;
    float depth = texelFetch(u_scene, min(stride * pixel, edge), 0).r, first = 0.0, last = 1.0, sum = 0.0;
    vec4 low = vec4(1e9), high = vec4(0.0), mean = vec4(0.0), bend = vec4(0.0);
    // The nearest marched pixels lie on this one's row, on its column or, in the middle of four, on two diagonals.
    for (int i = 0; i < 4; i++) {
        ivec2 corner = ivec2(i, i >> 1) & 1, at = (pixel >> 1) + odd * corner;
        vec4 there = marched(at);
        low = min(low, there);
        high = max(high, there);
        // With the next one outwards: how far the cubic curve lies from the straight line.
        bend += (there - marched(at + odd * (2 * corner - 1))) / 32.0;
        float end = texelFetch(u_scene, min(2 * stride * at, edge), 0).r;
        first = max(first, end);
        last = min(last, end);
        // The ray that ends most like this one counts most.
        float weight = 1.0 / (abs(end - depth) + 1e-7);
        mean += weight * there;
        sum += weight;
    }
    mean /= sum;
    fragColor = max(mean + bend, vec4(0.0));
    cover = stride > 1 ? vec4(fragColor.a) : hides(fragColor.rgb, fragColor.a);
    if (odd == ivec2(0)) return;
    bool bright = high.r > 0.1;
    if (any(greaterThan(shown(high) - shown(low), vec4(bright ? 0.04 : 0.08)))
          || any(greaterThan(abs(shown(fragColor) - shown(mean)), vec4(bright ? 0.002 : 0.006)))) discard;
    // What a ray gathers grows along it. One that ends between the others gathers no more and no less than they do. Farther
    // back it matters less where it ends the denser the smoke before that is.
    float bound = clamp(depth, last, first);
    vec2 centre = vec2(stride * pixel) + 0.5;
    float reach = depth < last ? 0.02 * radius / max(1.0 - fragColor.a, 1e-4) : 0.02 * radius;
    if (depth != bound && !(distance(worldAt(centre, depth), worldAt(centre, bound)) < reach)) discard;
}
