#version 450
layout(location = 0) out vec4 fragColor;
// Copyright (C) 2026 The MegaMek Team. SPDX-License-Identifier: GPL-3.0-or-later
layout(binding=0) uniform sampler2D u_source;
layout(binding=1) uniform sampler2D u_own;
layout(push_constant) uniform Blur { vec2 u_pixel; float u_core; };

// Dual filtering (Bjorge 2015): few bilinear fetches per level, and no grid shows through the steps.
void main() {
    vec2 uv = gl_FragCoord.xy * u_pixel;
#ifdef NARROW
    vec2 h = .5 * u_pixel;
    vec3 light = 4.0 * texture(u_source, uv).rgb;
    light += texture(u_source, uv + h).rgb + texture(u_source, uv - h).rgb;
    light += texture(u_source, uv + vec2(h.x, -h.y)).rgb + texture(u_source, uv - vec2(h.x, -h.y)).rgb;
    fragColor = vec4(light / 8.0, 1.0);
#else
    vec2 h = u_pixel;
    vec3 light = texture(u_source, uv + vec2(2.0 * h.x, 0.0)).rgb + texture(u_source, uv - vec2(2.0 * h.x, 0.0)).rgb;
    light += texture(u_source, uv + vec2(0.0, 2.0 * h.y)).rgb + texture(u_source, uv - vec2(0.0, 2.0 * h.y)).rgb;
    light += 2.0 * (texture(u_source, uv + h).rgb + texture(u_source, uv - h).rgb);
    light += 2.0 * (texture(u_source, uv + vec2(h.x, -h.y)).rgb + texture(u_source, uv - vec2(h.x, -h.y)).rgb);
    fragColor = vec4(mix(light / 12.0, texture(u_own, uv).rgb, u_core), 1.0);
#endif
}
