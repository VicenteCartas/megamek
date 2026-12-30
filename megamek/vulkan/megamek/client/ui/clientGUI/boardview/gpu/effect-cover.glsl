// Copyright (C) 2026 The MegaMek Team. SPDX-License-Identifier: GPL-3.0-or-later
// The second output of every effect: the light it adds and its opacity, for the hex labels and grid lines behind it
// (effect-beneath.glsl). Blended like the colour: a straight alpha blend takes the opacity as 1, an additive one as 0.
layout(location=1) out vec4 cover;
float brightest(vec3 color) { return max(color.r, max(color.g, color.b)); }
vec4 hides(vec3 light, float alpha) { return vec4(brightest(light), alpha, 0.0, alpha); }
