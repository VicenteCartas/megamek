#version 450
// Copyright (C) 2026 The MegaMek Team. SPDX-License-Identifier: GPL-3.0-or-later
// Lays the clouds over the scene. Of the coarse samples around a pixel those count that ended on the same surface.
layout(input_attachment_index = 0, set = 0, binding = 0) uniform subpassInput u_depth;
layout(set = 1, binding = 0) uniform sampler2D u_seen;
layout(set = 1, binding = 1) uniform sampler2D u_distance;
layout(push_constant) uniform Pixel { mat4 u_pixelToWorld; ivec4 u_area; float u_block, u_metre; int u_taps; };
layout(location = 0) out vec4 fragColor;
// EFFECT_COVER
// COLOR
void main() {
    vec4 a = u_pixelToWorld * vec4(gl_FragCoord.xy, 1.0, 1.0), b = u_pixelToWorld * vec4(gl_FragCoord.xy, subpassLoad(u_depth).r, 1.0);
    float land = distance(a.xyz / a.w, b.xyz / b.w);
    // Ground that slopes away from the view is one surface: its own slope is no gap. A jump in it is an edge, not a slope.
    vec2 slope = vec2(dFdx(land), dFdy(land)) * u_metre;
    slope *= step(abs(slope), vec2(2.5));
    vec2 at = (gl_FragCoord.xy - floor(u_block * .5) - .5) / u_block;
    ivec2 first = u_taps == 3 ? ivec2(round(at)) - 1 : ivec2(floor(at));
    vec4 sum = vec4(0.0);
    float weights = 0.0;
    bool whole = false;
    if (u_taps == 2) {
        // A thin haze over unbroken ground, which is nearly all of it, takes one filtered look.
        vec2 inside = clamp(at, vec2(u_area.xy), vec2(u_area.zw)), size = vec2(textureSize(u_seen, 0));
        vec4 land4 = textureGather(u_distance, (floor(inside) + 1.0) / size);
        vec4 ahead = vec4(dot(slope, (vec2(first) + vec2(0, 1) - at) * u_block), dot(slope, (vec2(first) + vec2(1, 1) - at) * u_block),
              dot(slope, (vec2(first) + vec2(1, 0) - at) * u_block), dot(slope, (vec2(first) - at) * u_block));
        whole = all(lessThan(abs((land4 - land) * u_metre - ahead), vec4(3.0)));
        if (whole) { sum = textureLod(u_seen, (inside + .5) / size, 0.0); weights = 1.0; }
    }
    // Nine of them, wide enough to even out the dither of the rays' first steps; four for a thin haze, which shows none.
    for (int k = 0; !whole && k < u_taps * u_taps; k++) {
        ivec2 i = first + ivec2(k % u_taps, k / u_taps);
        vec2 w = clamp(.5 * float(u_taps) - abs(vec2(i) - at), 0.0, 1.0);
        i = clamp(i, u_area.xy, u_area.zw);
        float gap = (texelFetch(u_distance, i, 0).r - land) * u_metre - dot(slope, (vec2(i) - at) * u_block);
        float weight = (w.x * w.y + .02) / (1.0 + gap * gap * .5);
        sum += weight * texelFetch(u_seen, i, 0);
        weights += weight;
    }
    sum /= weights;
    float opacity = 1.0 - sum.a;
    if (opacity < .002) discard;
    fragColor = vec4(shoulder(sum.rgb / opacity) * opacity, opacity);
    cover = hides(fragColor.rgb, fragColor.a);
}
