// Copyright (C) 2026 The MegaMek Team. SPDX-License-Identifier: GPL-3.0-or-later
// A tree or kit structure changing detail level draws at both for LEVEL_DISSOLVE seconds of detail time from when it
// began (v_levelDissolve, board-placement.glsl): the level it takes keeps the pixels of one screen pattern under its
// progress, the one it leaves the others, so each pixel shows one of them (and a tree's depth twin the same).
#ifdef levelDissolveFlag
layout(location=7) flat in float v_levelDissolve;

// Discards this level's pixel where the other level keeps it.
void levelDissolve(float detailTime) {
    if (v_levelDissolve == 0.0) { return; }
    float progress = clamp((detailTime - abs(v_levelDissolve)) * (1.0 / LEVEL_DISSOLVE), 0.0, 1.0);
    float pattern = ditherThreshold(gl_FragCoord.xy);
    if (v_levelDissolve > 0.0 ? pattern >= progress : pattern < progress) { discard; }
}
#endif
