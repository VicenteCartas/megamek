/* Copyright (C) 2026 The MegaMek Team. SPDX-License-Identifier: GPL-3.0-or-later */
package org.megamek.render.vulkan;

import static org.lwjgl.vulkan.VK11.*;
import static org.megamek.render.vulkan.VulkanDevice.check;

import java.awt.Rectangle;
import java.nio.ByteBuffer;
import java.nio.FloatBuffer;
import java.util.IdentityHashMap;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;

/**
 * World-space effects. One mapped upload per frame slot, read-only scene depth, no picking writes. Every fragment shader
 * writes a second output for the light and the opacity it lays over the hex labels (effect-cover.glsl), blended like its
 * colour.
 */
public final class VulkanEffects implements AutoCloseable {
    public enum Style {
        /** FLARE blends premultiplied colour: alpha 0 adds light, alpha 1 covers. */
        SMOKE, GLOW, PROJECTILE, BEAM, SPRAY, MIST, FLARE, SPLASH;

        private boolean additive() { return this == GLOW || this == PROJECTILE || this == BEAM; }
    }

    // Each quad has four perimeter vertices: position, UV, two effect parameters and packed RGBA8.
    private static final int STRIDE = 8 * Float.BYTES;
    private static final int QUAD = 4 * STRIDE;
    private static final int POSE = 12 * Float.BYTES;
    private final VulkanDevice gpu;
    private final long[] pipelines = new long[Style.values().length];
    private final IdentityHashMap<VkCommandBuffer, VulkanBuffer> slots = new IdentityHashMap<>();
    private final VulkanVolumes volumes;
    private long layout, models, volumePipeline;
    private long sparseLayout, sparsePool, finish, direct, flash;
    private int sparseFormat, lightFormat, idle;
    private VulkanImage ground;
    /** Terrain volumes are marched for every fourth pixel first, then every second, then every one. */
    private final Level[] levels = { new Level(4), new Level(2), new Level(1) };

    /** Images: the volumes over the scene's colours, then over them in white or, in the last level, their light, and a mask. */
    private static final class Level {
        final int stride;
        final VulkanImage[] images = new VulkanImage[3];
        long pass, frame, set, ground, spread, march;
        int width, height;

        Level(int stride) { this.stride = stride; }

        void release(VkDevice device) {
            vkDestroyFramebuffer(device, frame, null);
            frame = 0;
            for (int i = 0; i < 3; i++) {
                if (images[i] != null) { images[i].close(); images[i] = null; }
            }
        }
    }

    public VulkanEffects(VulkanDevice gpu, VulkanVolumes volumes) {
        this.gpu = gpu;
        this.volumes = volumes;
        try (var stack = MemoryStack.stackPush()) {
            var result = stack.mallocLong(1);
            var bindings = VkDescriptorSetLayoutBinding.calloc(3, stack);
            for (int i = 0; i < 3; i++) {
                bindings.get(i).binding(i).descriptorCount(1).stageFlags(VK_SHADER_STAGE_FRAGMENT_BIT)
                      .descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER);
            }
            check(vkCreateDescriptorSetLayout(gpu.handle(), VkDescriptorSetLayoutCreateInfo.calloc(stack).sType$Default()
                  .pBindings(bindings), null, result), "Create sparse volume layout");
            sparseLayout = result.get(0);
            var ranges = VkPushConstantRange.calloc(2, stack);
            ranges.get(0).stageFlags(VK_SHADER_STAGE_VERTEX_BIT).size(64);
            ranges.get(1).stageFlags(VK_SHADER_STAGE_FRAGMENT_BIT).offset(64).size(64);
            check(vkCreatePipelineLayout(gpu.handle(), VkPipelineLayoutCreateInfo.calloc(stack).sType$Default()
                  .pSetLayouts(stack.longs(volumes.layout(), sparseLayout)).pPushConstantRanges(ranges), null, result), "Create effects layout");
            layout = result.get(0);
        }
    }

    public boolean ready(Style style) { return pipelines[style.ordinal()] != 0; }

    /** All quad types share one stream. Build a style only when the scene first needs it. */
    public void prepareQuad(Style style, long cache, VulkanTarget target, ByteBuffer vertex, ByteBuffer fragment) {
        if (ready(style)) { return; }
        try (var stack = MemoryStack.stackPush()) {
            var binding = VkVertexInputBindingDescription.calloc(1, stack).stride(QUAD)
                  .inputRate(VK_VERTEX_INPUT_RATE_INSTANCE);
            var attributes = VkVertexInputAttributeDescription.calloc(7, stack);
            for (int i = 0; i < 4; i++) {
                attributes.get(i).location(i).offset(i * STRIDE).format(VK_FORMAT_R32G32B32_SFLOAT);
            }
            attributes.get(4).location(4).offset(16).format(VK_FORMAT_R32_SFLOAT);
            attributes.get(5).location(5).offset(20).format(VK_FORMAT_R32G32_SFLOAT);
            attributes.get(6).location(6).offset(28).format(VK_FORMAT_R8G8B8A8_UNORM);
            var input = VkPipelineVertexInputStateCreateInfo.calloc(stack).sType$Default()
                  .pVertexBindingDescriptions(binding).pVertexAttributeDescriptions(attributes);
            var depth = VkPipelineDepthStencilStateCreateInfo.calloc(stack).sType$Default().depthTestEnable(true)
                  .depthCompareOp(VK_COMPARE_OP_GREATER_OR_EQUAL);
            // The same blend on both attachments also works without independentBlend.
            var blends = VulkanGraphicsPipeline.premultiplied(stack, 2);
            for (var blend : blends) {
                if (style != Style.FLARE) { blend.srcColorBlendFactor(VK_BLEND_FACTOR_SRC_ALPHA); }
                if (style.additive()) {
                    blend.dstColorBlendFactor(VK_BLEND_FACTOR_ONE).srcAlphaBlendFactor(VK_BLEND_FACTOR_ZERO)
                          .dstAlphaBlendFactor(VK_BLEND_FACTOR_ONE);
                }
            }
            pipelines[style.ordinal()] = VulkanGraphicsPipeline.create(gpu, cache, target.effectPass(), layout,
                  vertex, fragment, input, VK_PRIMITIVE_TOPOLOGY_TRIANGLE_STRIP, depth, blends);
        }
    }

    public boolean modelsReady() { return models != 0; }

    public void prepareModels(long cache, VulkanTarget target, ByteBuffer modelVertex, ByteBuffer modelFragment,
          ByteBuffer volumeVertex, ByteBuffer volumeFragment) {
        if (modelsReady()) { return; }
        if (volumePipeline == 0) {
            volumePipeline = createVolumePipeline(cache, target.effectPass(), volumeVertex, volumeFragment, 8, false, 1);
        }
        try (var stack = MemoryStack.stackPush()) {
            var bindings = VkVertexInputBindingDescription.calloc(2, stack);
            bindings.get(0).stride(7 * Float.BYTES);
            bindings.get(1).binding(1).stride(POSE).inputRate(VK_VERTEX_INPUT_RATE_INSTANCE);
            var body = VkVertexInputAttributeDescription.calloc(5, stack);
            body.get(0).format(VK_FORMAT_R32G32B32_SFLOAT);
            body.get(1).location(1).offset(12).format(VK_FORMAT_R32G32B32A32_SFLOAT);
            for (int i = 0; i < 3; i++) {
                body.get(2 + i).location(2 + i).binding(1).offset(16 * i).format(VK_FORMAT_R32G32B32A32_SFLOAT);
            }
            var input = VkPipelineVertexInputStateCreateInfo.calloc(stack).sType$Default()
                  .pVertexBindingDescriptions(bindings).pVertexAttributeDescriptions(body);
            var depth = VkPipelineDepthStencilStateCreateInfo.calloc(stack).sType$Default().depthTestEnable(true)
                  .depthCompareOp(VK_COMPARE_OP_GREATER_OR_EQUAL);
            models = VulkanGraphicsPipeline.create(gpu, cache, target.effectPass(), layout, modelVertex, modelFragment,
                  input, VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST, depth, VulkanGraphicsPipeline.opaque(stack));
        }
    }

    /** A blinding flash is added to the finished picture. Here it only covers what is written on the ground. */
    public void prepareFlash(long cache, VulkanTarget target, ByteBuffer screen, ByteBuffer fragment) {
        if (flash != 0) { return; }
        try (var stack = MemoryStack.stackPush()) {
            flash = VulkanGraphicsPipeline.create(gpu, cache, target.effectPass(), layout, screen, fragment,
                  VkPipelineVertexInputStateCreateInfo.calloc(stack).sType$Default(), VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST,
                  VkPipelineDepthStencilStateCreateInfo.calloc(stack).sType$Default(),
                  VulkanGraphicsPipeline.premultiplied(stack, 2));
        }
    }

    public boolean terrainReady() { return levels[2].march != 0; }

    /** The last level keeps the opacity of fire and hex smoke alone, which the unit outline shader samples. */
    public void prepareTerrain(long cache, VulkanTarget target, ByteBuffer vertex, ByteBuffer fragment,
          ByteBuffer screen, ByteBuffer behind, ByteBuffer spread, ByteBuffer over) {
        if (terrainReady()) { return; }
        var device = gpu.handle();
        try (var stack = MemoryStack.stackPush()) {
            var result = stack.mallocLong(1);
            var size = VkDescriptorPoolSize.calloc(1, stack).type(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(9);
            check(vkCreateDescriptorPool(device, VkDescriptorPoolCreateInfo.calloc(stack).sType$Default().maxSets(3)
                  .pPoolSizes(size), null, result), "Create sparse volume pool");
            sparsePool = result.get(0);
            int use = VK_FORMAT_FEATURE_COLOR_ATTACHMENT_BLEND_BIT | VK_FORMAT_FEATURE_SAMPLED_IMAGE_BIT;
            // Fixed point cuts off what is brighter than white, volume by volume, as the scene's own format does.
            sparseFormat = gpu.imageFormat(stack, use, VK_FORMAT_R16G16B16A16_UNORM, VK_FORMAT_R16G16B16A16_SFLOAT);
            lightFormat = gpu.imageFormat(stack, use, VK_FORMAT_R8_UNORM, VK_FORMAT_R8G8B8A8_UNORM);
            var blend = VulkanGraphicsPipeline.premultiplied(stack, 2);
            // The spread takes the common radius of the volumes from the first of them.
            var binding = VkVertexInputBindingDescription.calloc(1, stack).stride(QUAD).inputRate(VK_VERTEX_INPUT_RATE_INSTANCE);
            var first = VkPipelineVertexInputStateCreateInfo.calloc(stack).sType$Default().pVertexBindingDescriptions(binding)
                  .pVertexAttributeDescriptions(VulkanVolumes.attributes(stack, 1));
            var free = VkPipelineDepthStencilStateCreateInfo.calloc(stack).sType$Default();
            var mask = VkPipelineDepthStencilStateCreateInfo.calloc(stack).sType$Default()
                  .depthTestEnable(true).depthWriteEnable(true).depthCompareOp(VK_COMPARE_OP_ALWAYS);
            for (var level : levels) {
                check(vkAllocateDescriptorSets(device, VkDescriptorSetAllocateInfo.calloc(stack).sType$Default()
                      .descriptorPool(sparsePool).pSetLayouts(stack.longs(sparseLayout)), result), "Allocate sparse volume set");
                level.set = result.get(0);
                level.pass = createSparsePass(stack, level.stride == 1 ? lightFormat : sparseFormat);
                level.ground = VulkanGraphicsPipeline.create(gpu, cache, level.pass, layout, screen, behind, first,
                      VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST, free, blend, VK_CULL_MODE_NONE, level.stride);
                if (level.stride < 4) {
                    level.spread = VulkanGraphicsPipeline.create(gpu, cache, level.pass, layout, screen, spread, first,
                          VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST, mask, blend, VK_CULL_MODE_NONE, level.stride);
                }
                level.march = createVolumePipeline(cache, level.pass, vertex, fragment, 7, true, level.stride);
            }
            direct = createVolumePipeline(cache, target.effectPass(), vertex, fragment, 7, false, 1);
            // The scene keeps its own alpha.
            for (var output : blend) { output.colorWriteMask(7); }
            finish = VulkanGraphicsPipeline.create(gpu, cache, target.effectPass(), layout, screen, over, first,
                  VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST, free, blend);
        }
    }

    private long createSparsePass(MemoryStack stack, int second) {
        var attachments = VkAttachmentDescription.calloc(3, stack);
        var colors = VkAttachmentReference.calloc(2, stack);
        for (int i = 0; i < 3; i++) {
            attachments.get(i).format(i == 0 ? sparseFormat : second).samples(VK_SAMPLE_COUNT_1_BIT)
                  .loadOp(VK_ATTACHMENT_LOAD_OP_CLEAR).storeOp(VK_ATTACHMENT_STORE_OP_STORE)
                  .stencilLoadOp(VK_ATTACHMENT_LOAD_OP_DONT_CARE).stencilStoreOp(VK_ATTACHMENT_STORE_OP_DONT_CARE)
                  .initialLayout(VK_IMAGE_LAYOUT_UNDEFINED).finalLayout(VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
            if (i < 2) { colors.get(i).attachment(i).layout(VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL); }
        }
        attachments.get(2).format(VK_FORMAT_D16_UNORM).storeOp(VK_ATTACHMENT_STORE_OP_DONT_CARE)
              .finalLayout(VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL);
        var subpass = VkSubpassDescription.calloc(1, stack).pipelineBindPoint(VK_PIPELINE_BIND_POINT_GRAPHICS)
              .colorAttachmentCount(2).pColorAttachments(colors).pDepthStencilAttachment(VkAttachmentReference.calloc(stack)
                    .attachment(2).layout(VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL));
        int draw = VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT | VulkanTarget.DEPTH_STAGES;
        int write = VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT;
        var deps = VkSubpassDependency.calloc(2, stack);
        deps.get(0).srcSubpass(VK_SUBPASS_EXTERNAL).dstSubpass(0)
              .srcStageMask(draw | VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT)
              .srcAccessMask(write | VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT | VK_ACCESS_SHADER_READ_BIT)
              .dstStageMask(draw).dstAccessMask(write | VK_ACCESS_COLOR_ATTACHMENT_READ_BIT | VulkanTarget.DEPTH_ACCESS);
        deps.get(1).srcSubpass(0).dstSubpass(VK_SUBPASS_EXTERNAL)
              .srcStageMask(VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT).srcAccessMask(write)
              .dstStageMask(VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT).dstAccessMask(VK_ACCESS_SHADER_READ_BIT);
        var result = stack.mallocLong(1);
        check(vkCreateRenderPass(gpu.handle(), VkRenderPassCreateInfo.calloc(stack).sType$Default().pAttachments(attachments)
              .pSubpasses(subpass).pDependencies(deps), null, result), "Create sparse volume pass");
        return result.get(0);
    }

    /** A frame without fire and smoke. After ten seconds or so of them the images go: no frame that used them is still drawn. */
    public void rest() {
        if (ground != null && ++idle == 600) { releaseSparse(); }
    }

    private void releaseSparse() {
        for (var level : levels) { level.release(gpu.handle()); }
        ground = null;
        idle = 0;
    }

    /** False without the memory. Nothing uses the images before the first draw, and a resize retires every command that did. */
    private boolean fitSparse(VulkanTarget target, MemoryStack stack) {
        idle = 0;
        if (ground == target.color()) { return levels[2].frame != 0; }
        releaseSparse();
        ground = target.color();
        // They only save time. A card that is nearly full keeps its room for the board. 17 bytes a pixel in all.
        if (gpu.spareLocalBytes() < 4L * 17 * target.width() * target.height()) { return false; }
        try {
            createSparse(target, stack);
            return true;
        } catch (VulkanDevice.MemoryFull full) {
            for (var level : levels) { level.release(gpu.handle()); }
            return false;
        }
    }

    private void createSparse(VulkanTarget target, MemoryStack stack) {
        for (var level : levels) {
            // One more than fits, or two, above the last level: every pixel of the next one lies between four of these.
            level.width = target.width() / level.stride + level.stride / 2;
            level.height = target.height() / level.stride + level.stride / 2;
            for (int i = 0; i < 3; i++) {
                level.images[i] = i < 2 ? new VulkanImage(gpu, level.width, level.height,
                      i == 1 && level.stride == 1 ? lightFormat : sparseFormat,
                      VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK_IMAGE_USAGE_SAMPLED_BIT, VK_IMAGE_ASPECT_COLOR_BIT)
                      : new VulkanImage(gpu, level.width, level.height, VK_FORMAT_D16_UNORM,
                            VK_IMAGE_USAGE_DEPTH_STENCIL_ATTACHMENT_BIT, VK_IMAGE_ASPECT_DEPTH_BIT);
            }
            var result = stack.mallocLong(1);
            check(vkCreateFramebuffer(gpu.handle(), VkFramebufferCreateInfo.calloc(stack).sType$Default().renderPass(level.pass)
                  .width(level.width).height(level.height).layers(1).pAttachments(stack.longs(level.images[0].view(),
                        level.images[1].view(), level.images[2].view())), null, result), "Create sparse volume framebuffer");
            level.frame = result.get(0);
            long[] views = { level.images[0].view(), level.images[1].view(), ground.alternateView() };
            var writes = VkWriteDescriptorSet.calloc(3, stack);
            for (int i = 0; i < 3; i++) {
                writes.get(i).sType$Default().dstSet(level.set).dstBinding(i)
                      .descriptorCount(1).descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                      .pImageInfo(VkDescriptorImageInfo.calloc(1, stack).imageView(views[i]).sampler(volumes.noiseSampler())
                            .imageLayout(VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL));
            }
            vkUpdateDescriptorSets(gpu.handle(), writes, null);
        }
    }

    private long createVolumePipeline(long cache, long pass, ByteBuffer vertex, ByteBuffer fragment,
          int vectors, boolean masked, int stride) {
        // Both volume types occupy one quad slot. Terrain leaves the final vec4 unbound.
        try (var stack = MemoryStack.stackPush()) {
            var binding = VkVertexInputBindingDescription.calloc(1, stack).stride(QUAD)
                  .inputRate(VK_VERTEX_INPUT_RATE_INSTANCE);
            var attributes = VulkanVolumes.attributes(stack, vectors);
            var input = VkPipelineVertexInputStateCreateInfo.calloc(stack).sType$Default()
                  .pVertexBindingDescriptions(binding).pVertexAttributeDescriptions(attributes);
            return VulkanGraphicsPipeline.create(gpu, cache, pass, layout, vertex, fragment, input,
                  VK_PRIMITIVE_TOPOLOGY_TRIANGLE_STRIP, VkPipelineDepthStencilStateCreateInfo.calloc(stack).sType$Default()
                        .depthTestEnable(masked).depthCompareOp(VK_COMPARE_OP_GREATER_OR_EQUAL),
                  VulkanGraphicsPipeline.premultiplied(stack, 2), VK_CULL_MODE_FRONT_BIT, stride);
        }
    }

    /** Static triangles in local coordinates, shared by all instances and frame slots. */
    public final class Model implements AutoCloseable {
        private final VulkanBuffer buffer;
        private final int points;

        public Model(float[] xyzRgba) {
            if (xyzRgba.length % (3 * 7) != 0) { throw new IllegalArgumentException("Expected triangle list"); }
            points = xyzRgba.length / 7;
            buffer = new VulkanBuffer(gpu, Math.multiplyExact(xyzRgba.length, Float.BYTES),
                  VK_BUFFER_USAGE_VERTEX_BUFFER_BIT, true);
            buffer.mapped().asFloatBuffer().put(xyzRgba);
        }

        @Override
        public void close() { buffer.close(); }
    }

    /** Groups borrow consecutive ranges in this slot. The caller has waited for the slot's previous use. */
    public Pass begin(VkCommandBuffer cmd, VulkanTarget target, int instances, int models, float[] view) {
        int bytes = Math.addExact(Math.multiplyExact(instances, QUAD), Math.multiplyExact(models, POSE));
        var buffer = VulkanBuffer.fit(gpu, slots.get(cmd), bytes, VK_BUFFER_USAGE_VERTEX_BUFFER_BIT);
        slots.put(cmd, buffer);
        try (var stack = MemoryStack.stackPush()) {
            VulkanGraphicsPipeline.viewport(cmd, target.width(), target.height(), stack);
            vkCmdPushConstants(cmd, layout, VK_SHADER_STAGE_VERTEX_BIT, 0, stack.mallocFloat(16).put(0, view, 0, 16));
        }
        return new Pass(cmd, target, buffer);
    }

    public final class Pass implements AutoCloseable {
        private final VkCommandBuffer cmd;
        private final VulkanTarget target;
        private final FloatBuffer vertices;
        private final long stream;
        private int offset;
        private boolean begun;

        private Pass(VkCommandBuffer cmd, VulkanTarget target, VulkanBuffer buffer) {
            this.cmd = cmd;
            this.target = target;
            stream = buffer.handle();
            vertices = buffer.mapped().asFloatBuffer();
        }

        /** Start lazily: hex smoke alone needs only its own passes. The instance stream spans them all. */
        private void begin() {
            if (begun) { return; }
            target.beginEffects(cmd);
            try (var stack = MemoryStack.stackPush()) { bindScene(stack); }
            begun = true;
        }

        private void bindScene(MemoryStack stack) {
            vkCmdBindDescriptorSets(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, layout, 0,
                  stack.longs(volumes.descriptors(target, stack)), null);
        }

        /** Opaque instances precede the blended streams. Poses are the first three rows of affine matrices. */
        public int draw(Model model, float[] transforms, int count) {
            if (count == 0) { return 0; }
            if (offset > 0) { throw new IllegalStateException("Opaque effects must precede quads"); }
            begin();
            try (var stack = MemoryStack.stackPush()) {
                vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, models);
                vkCmdBindVertexBuffers(cmd, 0, stack.longs(model.buffer.handle(), stream),
                      stack.longs(0, vertices.position() * (long) Float.BYTES));
                vertices.put(transforms, 0, count * (POSE / Float.BYTES));
                vkCmdDraw(cmd, model.points, count, 0, 0);
            }
            return 1;
        }

        private void append(float[] source, int first, int count) {
            if (offset == 0) {
                try (var stack = MemoryStack.stackPush()) {
                    vkCmdBindVertexBuffers(cmd, 0, stack.longs(stream),
                          stack.longs(vertices.position() * (long) Float.BYTES));
                }
            }
            vertices.put(source, first * (QUAD / Float.BYTES), count * (QUAD / Float.BYTES));
        }

        public void light(float r, float g, float b) {
            try (var stack = MemoryStack.stackPush()) {
                vkCmdPushConstants(cmd, layout, VK_SHADER_STAGE_FRAGMENT_BIT, 64, stack.floats(r, g, b));
            }
        }

        /**
         * Back-to-front terrain volumes, 32 floats per instance. The transform replaces the particle light. Each level spreads
         * what the one before has marched and marches the pixels between that differ too much from each other. The areas are
         * disjoint and hold all volumes. Smoke that is small on the screen is too fine for every fourth pixel.
         */
        public int drawTerrain(float[] source, int count, float[] pixelToWorld, Rectangle[] areas, int areaCount, boolean small) {
            if (count == 0) { return 0; }
            if (!terrainReady()) { throw new IllegalStateException("Volume pipeline not prepared"); }
            append(source, 0, count);
            int first = small ? 1 : 0;
            try (var stack = MemoryStack.stackPush()) {
                vkCmdPushConstants(cmd, layout, VK_SHADER_STAGE_FRAGMENT_BIT, 64, stack.floats(pixelToWorld));
                if (!fitSparse(target, stack)) {
                    // March every pixel into the scene. The unit outline then shows through the smoke undimmed.
                    begin();
                    vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, direct);
                    vkCmdDraw(cmd, 14, count, 0, offset);
                    offset += count;
                    return 1;
                }
                if (begun) { target.end(cmd); }
                begun = false;
                bindScene(stack);
                VulkanVolumes.readDepth(cmd, stack, target.depth(), true);
                target.filterColor(stack, cmd, true);
                for (int i = first; i < levels.length; i++) { march(levels[i], i > first, count, areas, areaCount, stack); }
                VulkanVolumes.readDepth(cmd, stack, target.depth(), false);
                target.filterColor(stack, cmd, false);
                target.plumes(levels[2].images[0]);
                begin();
                vkCmdBindDescriptorSets(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, layout, 1, stack.longs(levels[2].set), null);
                VulkanGraphicsPipeline.viewport(cmd, target.width(), target.height(), stack);
                cover(finish, 1, areas, areaCount, stack);
                VulkanGraphicsPipeline.viewport(cmd, target.width(), target.height(), stack);
            }
            offset += count;
            return (levels.length - first) * (1 + 2 * areaCount);
        }

        private void march(Level level, boolean spread, int count, Rectangle[] areas, int areaCount, MemoryStack stack) {
            var before = levels[level.stride == 1 ? 1 : 0];
            vkCmdBindDescriptorSets(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, layout, 1, stack.longs(before.set), null);
            var info = VkRenderPassBeginInfo.calloc(stack).sType$Default().renderPass(level.pass).framebuffer(level.frame)
                  .pClearValues(VkClearValue.calloc(3, stack));
            info.renderArea().extent().set(level.width, level.height);
            vkCmdBeginRenderPass(cmd, info, VK_SUBPASS_CONTENTS_INLINE);
            VulkanGraphicsPipeline.viewport(cmd, level.width, level.height, stack);
            cover(level.ground, level.stride, areas, areaCount, stack);
            // The centre of each pixel here is that of a pixel of the scene.
            float shift = .5f - .5f / level.stride;
            var view = VkViewport.calloc(1, stack).x(shift).y(shift).width((float) target.width() / level.stride)
                  .height((float) target.height() / level.stride).maxDepth(1);
            if (spread) {
                // What is spread lies nearer than all volumes: they skip it. The triangle covers the picture's last pixels too.
                vkCmdSetViewport(cmd, 0, VkViewport.calloc(1, stack).width(level.width).height(level.height).minDepth(1).maxDepth(1));
                cover(level.spread, level.stride, areas, areaCount, stack);
            }
            VulkanGraphicsPipeline.viewport(cmd, level.width, level.height, stack);
            vkCmdSetViewport(cmd, 0, view);
            vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, level.march);
            vkCmdDraw(cmd, 14, count, 0, offset);
            vkCmdEndRenderPass(cmd);
        }

        private void cover(long pipeline, int stride, Rectangle[] areas, int count, MemoryStack stack) {
            vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, pipeline);
            var scissor = VkRect2D.calloc(1, stack);
            for (int i = 0; i < count; i++) {
                int x = areas[i].x / stride, y = areas[i].y / stride;
                scissor.offset().set(x, y);
                scissor.extent().set((areas[i].x + areas[i].width) / stride + 1 - x, (areas[i].y + areas[i].height) / stride + 1 - y);
                vkCmdSetScissor(cmd, 0, scissor);
                vkCmdDraw(cmd, 3, 1, 0, offset);
            }
        }

        public int drawVolumes(float[] source, int count, float[] pixelToWorld) {
            if (count == 0) { return 0; }
            if (volumePipeline == 0) { throw new IllegalStateException("Volume pipeline not prepared"); }
            begin();
            append(source, 0, count);
            try (var stack = MemoryStack.stackPush()) {
                vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, volumePipeline);
                vkCmdPushConstants(cmd, layout, VK_SHADER_STAGE_FRAGMENT_BIT, 64, stack.floats(pixelToWorld));
                vkCmdDraw(cmd, 14, count, 0, offset);
            }
            offset += count;
            return 1;
        }

        /** The flash as {@code flash-cover.frag} takes it, then the picture's size. The last of the pass. */
        public int drawFlash(float[] parameters) {
            begin();
            try (var stack = MemoryStack.stackPush()) {
                vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, flash);
                vkCmdPushConstants(cmd, layout, VK_SHADER_STAGE_FRAGMENT_BIT, 64, stack.floats(parameters));
                vkCmdDraw(cmd, 3, 1, 0, 0);
            }
            return 1;
        }

        public int draw(Style style, float[] source, int first, int count) {
            if (count == 0) { return 0; }
            if (!ready(style)) { throw new IllegalStateException("Unprepared quad style " + style); }
            begin();
            append(source, first, count);
            vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, pipelines[style.ordinal()]);
            vkCmdDraw(cmd, 4, count, 0, offset);
            offset += count;
            return 1;
        }

        @Override
        public void close() { if (begun) { target.end(cmd); } }
    }

    @Override
    public void close() {
        slots.values().forEach(VulkanBuffer::close);
        slots.clear();
        for (int i = 0; i < pipelines.length; i++) {
            vkDestroyPipeline(gpu.handle(), pipelines[i], null);
            pipelines[i] = 0;
        }
        releaseSparse();
        for (var level : levels) {
            vkDestroyPipeline(gpu.handle(), level.ground, null);
            vkDestroyPipeline(gpu.handle(), level.spread, null);
            vkDestroyPipeline(gpu.handle(), level.march, null);
            vkDestroyRenderPass(gpu.handle(), level.pass, null);
            level.march = 0;
        }
        vkDestroyPipeline(gpu.handle(), finish, null);
        vkDestroyPipeline(gpu.handle(), direct, null);
        vkDestroyPipeline(gpu.handle(), flash, null);
        flash = 0;
        vkDestroyDescriptorPool(gpu.handle(), sparsePool, null);
        vkDestroyPipeline(gpu.handle(), volumePipeline, null);
        volumePipeline = 0;
        vkDestroyPipeline(gpu.handle(), models, null);
        models = 0;
        vkDestroyPipelineLayout(gpu.handle(), layout, null);
        vkDestroyDescriptorSetLayout(gpu.handle(), sparseLayout, null);
        layout = 0;
    }
}
