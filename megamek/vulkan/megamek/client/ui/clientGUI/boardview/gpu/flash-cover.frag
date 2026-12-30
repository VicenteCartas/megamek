#version 450
// Copyright (C) 2026 The MegaMek Team. SPDX-License-Identifier: GPL-3.0-or-later
// The grade adds a nuclear flash to the whole picture later on. It outshines the hex labels as it does the ground.
layout(push_constant) uniform Flash { layout(offset=64) vec4 u_flash; vec3 u_centre; layout(offset=96) vec2 u_size; };
layout(location=0) out vec4 fragColor;
// EFFECT_COVER
// FLASH_GLARE
void main() {
    vec2 uv = gl_FragCoord.xy / u_size;
    fragColor = vec4(0.0);
    cover = hides(flashGlare(vec2(uv.x, 1.0 - uv.y), u_flash, u_centre), 0.0);
}
