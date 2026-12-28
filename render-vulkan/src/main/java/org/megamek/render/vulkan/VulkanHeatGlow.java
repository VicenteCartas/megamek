/* Copyright (C) 2026 The MegaMek Team. SPDX-License-Identifier: GPL-3.0-or-later */
package org.megamek.render.vulkan;

import static org.lwjgl.vulkan.VK11.*;
import static org.megamek.render.vulkan.VulkanDevice.check;

import java.nio.ByteBuffer;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;

/**
 * The camera's halo around lava, fire, lamps and weapons. Extract their light at quarter resolution using the composite's
 * depth and mask, halve it down to a few dozen texels, then widen it back up level by level. The sum of the levels has a
 * bright core and a long, faint tail.
 */
final class VulkanHeatGlow implements AutoCloseable {
    private static final int FORMAT = VK_FORMAT_R16G16B16A16_SFLOAT;
    private static final int LEVELS = 5;
    private final VulkanDevice gpu;
    private final VkDevice device;
    private final long[] pipelines = new long[3];
    /** The levels' light on the way down, then the wider light of every level but the last on the way up. */
    private final VulkanImage[] images = new VulkanImage[2 * LEVELS - 1];
    private final long[] frames = new long[images.length];
    /** One step per image after the first, reading the level above it and, on the way up, its own light. */
    private final VulkanScreenFilter[] steps = new VulkanScreenFilter[images.length - 1];
    private long pass;
    private int width, height;

    VulkanHeatGlow(VulkanDevice gpu, long cache, long layout, ByteBuffer vertex, VulkanComposite.Heat heat) {
        this.gpu = gpu;
        device = gpu.handle();
        try (var stack = MemoryStack.stackPush()) {
            for (int i = 0; i < steps.length; i++) { steps[i] = new VulkanScreenFilter(gpu, 2, VK_FILTER_LINEAR); }
            pass = VulkanScreenFilter.colorPass(device, FORMAT, VK_ATTACHMENT_LOAD_OP_DONT_CARE, false);
            pipelines[0] = VulkanGraphicsPipeline.create(gpu, cache, pass, layout, vertex, heat.extract(),
                  VkPipelineVertexInputStateCreateInfo.calloc(stack).sType$Default(),
                  VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST, null,
                  VkPipelineColorBlendAttachmentState.calloc(1, stack).colorWriteMask(15));
            pipelines[1] = steps[0].pipeline(cache, pass, vertex, heat.narrow(), false);
            pipelines[2] = steps[0].pipeline(cache, pass, vertex, heat.widen(), false);
        } catch (RuntimeException | Error failure) {
            close();
            throw failure;
        }
    }

    long sampler() { return steps[0].sampler(); }

    /** The owner drains submissions before changing scene resolution or retiring this board. */
    VulkanImage prepare(MemoryStack stack, VulkanTarget target) {
        int w = (target.width() + 3) / 4;
        int h = (target.height() + 3) / 4;
        int last = images.length - 1;
        if (images[last] != null && width == w && height == h) { return images[last]; }
        releaseTargets();
        width = w;
        height = h;
        try {
            int usage = VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK_IMAGE_USAGE_SAMPLED_BIT;
            var result = stack.mallocLong(1);
            var info = VkFramebufferCreateInfo.calloc(stack).sType$Default().renderPass(pass).layers(1);
            for (int i = 0; i <= last; i++) {
                images[i] = new VulkanImage(gpu, size(w, i), size(h, i), FORMAT, usage, VK_IMAGE_ASPECT_COLOR_BIT);
                info.width(size(w, i)).height(size(h, i)).pAttachments(stack.longs(images[i].view()));
                check(vkCreateFramebuffer(device, info, null, result), "Create glow framebuffer");
                frames[i] = result.get(0);
                if (i > 0) { steps[i - 1].inputs(images[i - 1], images[level(i)]); }
            }
            return images[last];
        } catch (RuntimeException | Error failure) {
            releaseTargets();
            throw failure;
        }
    }

    private static int level(int image) { return image < LEVELS ? image : 2 * (LEVELS - 1) - image; }

    private static int size(int quarter, int image) { return Math.max(1, quarter >> level(image)); }

    void draw(MemoryStack stack, VkCommandBuffer cmd, VulkanTarget depth, long layout, long set, float[] field,
          boolean wide) {
        if (depth != null) { depth.filterDepth(stack, cmd, true); }
        vkCmdBindDescriptorSets(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, layout, 0, stack.longs(set), null);
        vkCmdPushConstants(cmd, layout, VK_SHADER_STAGE_FRAGMENT_BIT, 0, stack.floats(field));
        VulkanGraphicsPipeline.viewport(cmd, width, height, stack);
        var info = VkRenderPassBeginInfo.calloc(stack).sType$Default().renderPass(pass);
        int last = images.length - 1;
        for (int i = 0; i <= last; i++) {
            // A narrow halo takes the first level down straight back up.
            if (!wide && i > 1 && i < last) { continue; }
            int to = wide || i != 1 ? i : last - 1;
            if (i > 0) {
                steps[i - 1].bind(stack, cmd, size(width, i), size(height, i));
                // Every level of the wide halo keeps a core of its own light. The narrow one is all blur.
                steps[i - 1].push(stack, cmd, wide ? .3f : 0);
            }
            info.renderArea().extent().set(size(width, i), size(height, i));
            vkCmdBeginRenderPass(cmd, info.framebuffer(frames[to]), VK_SUBPASS_CONTENTS_INLINE);
            vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, pipelines[i == 0 ? 0 : i < LEVELS ? 1 : 2]);
            vkCmdDraw(cmd, 3, 1, 0, 0);
            vkCmdEndRenderPass(cmd);
            if (i == 0 && depth != null) { depth.filterDepth(stack, cmd, false); }
        }
    }

    private void releaseTargets() {
        for (int i = 0; i < images.length; i++) {
            vkDestroyFramebuffer(device, frames[i], null);
            frames[i] = 0;
            if (images[i] != null) { images[i].close(); images[i] = null; }
        }
    }

    @Override
    public void close() {
        releaseTargets();
        for (long pipeline : pipelines) { vkDestroyPipeline(device, pipeline, null); }
        vkDestroyRenderPass(device, pass, null);
        for (var step : steps) { if (step != null) { step.close(); } }
    }
}
