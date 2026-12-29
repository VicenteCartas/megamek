/* Copyright (C) 2026 The MegaMek Team. SPDX-License-Identifier: GPL-3.0-or-later */
package org.megamek.render.vulkan;

import static org.lwjgl.vulkan.VK11.*;

import java.util.Arrays;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;

/**
 * What the ground's material came to at each pixel. A parallel view at rest reads it back and only lights it. A pan moves
 * by whole pixels, wraps around the edges of the store and computes just the pixels that came into view.
 */
final class VulkanGroundStore implements AutoCloseable {
    private final VulkanDevice gpu;
    /** Normal with a tag, pigment, finish: planes of words that mesh.frag packs. With lava crust a fourth holds its glow. */
    private final int words;
    private float[] key = {};
    private int width, height, x, y, stepX, stepY;
    private boolean fresh, current;
    private VulkanBuffer buffer;

    VulkanGroundStore(VulkanDevice gpu, boolean crust) {
        this.gpu = gpu;
        words = crust ? 4 : 3;
    }

    /** Null until a frame could use it, and without the memory. */
    VulkanBuffer buffer() { return buffer; }

    /**
     * Whether this frame draws the ground with the pipelines of the store. The first frame after a change of what the
     * material depends on, beside its place, does so without writing: the next one may differ again. A view that keeps
     * turning is not {@code ready}. The ordinary pipelines round the material to the same words, so that does not show.
     */
    boolean keeps(VkCommandBuffer cmd, VulkanTarget target, boolean usable, boolean ready, float[] next, int nextX, int nextY) {
        if (width != target.width() || height != target.height()) {
            // Whoever resized the target has waited for the frames that used it.
            close();
            width = target.width();
            height = target.height();
        }
        boolean same = usable && Arrays.equals(key, next);
        fresh |= !same;
        key = next;
        stepX = nextX - x;
        stepY = nextY - y;
        x = nextX;
        y = nextY;
        if (usable && buffer == null) {
            int bytes = words * Integer.BYTES * width * height;
            // It only saves time. A card that is nearly full keeps its room for the board.
            if (gpu.spareLocalBytes() < 4L * bytes) { return false; }
            try {
                buffer = new VulkanBuffer(gpu, bytes,
                      VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK_BUFFER_USAGE_TRANSFER_DST_BIT, false);
            } catch (VulkanDevice.MemoryFull full) {
                return false;
            }
            fresh = true;
        }
        if (!usable || !ready) { return false; }
        current = same;
        if (!same) { return true; }
        try (var stack = MemoryStack.stackPush()) {
            var wait = VkMemoryBarrier.calloc(1, stack).sType$Default().srcAccessMask(VK_ACCESS_SHADER_WRITE_BIT)
                  .dstAccessMask(VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT | VK_ACCESS_TRANSFER_WRITE_BIT);
            vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT,
                  VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT | VK_PIPELINE_STAGE_TRANSFER_BIT, 0, wait, null, null);
            if (fresh) {
                // A packed normal never has all its bits set.
                vkCmdFillBuffer(cmd, buffer.handle(), 0, VK_WHOLE_SIZE, -1);
                wait.srcAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT);
                vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT, 0, wait, null, null);
                fresh = false;
                stepX = width;
            }
        }
        return true;
    }

    /** Whether this frame reads and writes it. */
    boolean current() { return current; }

    /** How far the view went since the last frame, or past every pixel when the store was empty before this one. */
    int stepX() { return stepX; }

    int stepY() { return stepY; }

    @Override
    public void close() {
        if (buffer != null) { buffer.close(); buffer = null; }
    }
}
