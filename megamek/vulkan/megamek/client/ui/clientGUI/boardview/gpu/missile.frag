#version 450
layout(location = 0) out vec4 fragColor;
// EFFECT_COVER
// Copyright (C) 2026 The MegaMek Team. SPDX-License-Identifier: GPL-3.0-or-later
layout(location=2) in vec4 v_color;
// Imported GLB factors and vertex colors are linear before the batch multiplies and interpolates them.
void main() {
    fragColor = v_color;
    cover = hides(v_color.rgb, 1.0);
}
