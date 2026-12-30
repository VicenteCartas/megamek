#version 450
// Copyright (C) 2026 The MegaMek Team. SPDX-License-Identifier: GPL-3.0-or-later
// The last level of the sparse march back to the scene: its colours replace the scene's, its cover lies over the others'.
layout(location=0) out vec4 color;
layout(location=1) out vec4 cover;
layout(set=1, binding=0) uniform sampler2D u_color;
layout(set=1, binding=1) uniform sampler2D u_light;
void main() {
    ivec2 pixel = ivec2(gl_FragCoord.xy);
    vec4 smoke = texelFetch(u_color, pixel, 0);
    color = vec4(smoke.rgb, 1.0);
    cover = vec4(texelFetch(u_light, pixel, 0).r, smoke.a, 0.0, smoke.a);
}
