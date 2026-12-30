// Copyright (C) 2026 The MegaMek Team. SPDX-License-Identifier: GPL-3.0-or-later
// What is written on the ground, under this frame's effects (effect-cover.glsl): how much of its own light arrives, and how
// much of the pixel's light is still that of the ground, which dark ink takes away. Both fade exactly as the ground does.
vec2 beneath(vec2 cover, float ground) {
    // With the effects' own light no brighter than white, as the scene's format holds them.
    vec2 light = min(vec2(1.0, ground) * (1.0 - cover.y), 1.0 - cover.x);
    // Half a step of the cover's 8 bits is about all the light of dense smoke at night.
    return vec2(light.x, light.y / max(light.y + cover.x + .002 * cover.y, 1e-4));
}
