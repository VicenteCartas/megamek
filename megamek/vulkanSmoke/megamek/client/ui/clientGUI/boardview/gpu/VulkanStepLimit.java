/* Copyright (C) 2026 The MegaMek Team. SPDX-License-Identifier: GPL-3.0-or-later */
package megamek.client.ui.clientGUI.boardview.gpu;

/**
 * Tells when a check no longer gets on. Each step has its own time: with empty pipeline caches, or while other programs
 * use the card and the processor, all steps together take far longer than one stall, and the window presents any number
 * of frames before the client's thread answers.
 */
final class VulkanStepLimit {
    private static final long NANOS = 30_000_000_000L;
    private Object step;
    private long deadline;

    /** Whether the check has stood at this step for half a minute. */
    boolean stalled(Object step) {
        if (!step.equals(this.step)) {
            this.step = step;
            deadline = System.nanoTime() + NANOS;
        }
        return System.nanoTime() > deadline;
    }
}
