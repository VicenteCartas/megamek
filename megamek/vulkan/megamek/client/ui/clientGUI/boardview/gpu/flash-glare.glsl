// Copyright (C) 2026 The MegaMek Team. SPDX-License-Identifier: GPL-3.0-or-later
// A whiteout across the whole view, with a round glare around the fireball.
vec3 flashGlare(vec2 uv, vec4 flash, vec3 centre) {
    vec2 offset = (uv - centre.xy) * vec2(centre.z, 1.0);
    return flash.rgb * (.4 + 3.0 * exp(-dot(offset, offset) * flash.a));
}
