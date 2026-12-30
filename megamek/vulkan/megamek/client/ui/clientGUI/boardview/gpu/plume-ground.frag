#version 450
// Copyright (C) 2026 The MegaMek Team. SPDX-License-Identifier: GPL-3.0-or-later
// The scene's colour where the sparse march starts, at one pixel of each square of them. The last level's go back the same way.
layout(constant_id=0) const int stride = 1;
layout(location=0) out vec4 sparse;
layout(location=1) out vec4 white;
layout(set=1, binding=2) uniform sampler2D u_color;
void main() {
    sparse = vec4(texelFetch(u_color, min(stride * ivec2(gl_FragCoord.xy), textureSize(u_color, 0) - 1), 0).rgb, 0.0);
    // The last level keeps only the opacity there.
    white = stride == 1 ? vec4(0.0) : sparse;
}
