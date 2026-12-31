/* Copyright (C) 2026 The MegaMek Team. SPDX-License-Identifier: GPL-3.0-or-later */
package org.megamek.render.vulkan;

import static org.lwjgl.vulkan.KHRFragmentShadingRate.*;
import static org.lwjgl.vulkan.VK11.*;
import static org.megamek.render.vulkan.VulkanDevice.check;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.List;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;
import org.megamek.render.InstancePass;

/**
 * Draw compatible meshes using GPU-written visibility and instance counts. Wireframe pulls packed vertices
 * through the original index stream. Offsets are byte offsets into the arena.
 */
public final class VulkanMeshPass implements AutoCloseable {
    private static final int COMMAND_SIZE = InstancePass.COMMAND_WORDS * Integer.BYTES;
    private static final int INSTANCE_SIZE = InstancePass.INSTANCE_FLOATS * Float.BYTES;
    private static final int CAMERA_BYTES = 32 * Float.BYTES;
    /**
     * Leave a narrow guard band in reversed D32. The first visible fragment must win strict GREATER,
     * including equal-depth ties for picking.
     */
    private static final int PREPASS_BIAS = -4;
    /** The descriptor set in which a vertex stage reads the instance records itself, instead of as vertex attributes. */
    private static final int RECORDS = 2;
    private static final int PUSH_STAGES = VK_SHADER_STAGE_VERTEX_BIT | VK_SHADER_STAGE_FRAGMENT_BIT;
    private final VkDevice device;
    private final int limit;
    private final VulkanMaterials materials;
    private enum Input {
        MESH, PRIMED, PREPASS, EXACT_DEPTH, RIGID, MASK, WIREFRAME, UNIT, TEMPLATE, PLANT, COVERAGE, COAT,
        TRANSMISSION, TRANSLUCENT, OVERLAY, FRAGMENTS
    }
    private final IdentityHashMap<VkCommandBuffer, Pieces> fragments;
    private final boolean wireframe, template, overlay, units, receiver, rated, records;
    private long layout, pipeline;
    private final VulkanTarget pipelineTarget;
    private Program reusable;

    /** A contiguous piece of the casualty mesh, in the order it must be blended. */
    public interface Fragment {
        int first();

        int count();
    }

    /** Share the unit vertex layout. A cut rarely changes, while each rigid piece moves independently every frame. */
    private static final class Pieces implements AutoCloseable {
        VulkanBuffer buffer;
        long version = -1;
        int commandOffset, vertexOffset;

        @Override
        public void close() {
            if (buffer != null) { buffer.close(); }
        }
    }

    /** Only the native program survives a board swap. No descriptor sets, geometry or material images. */
    record Program(long pass, Input input, int[] constants, ByteBuffer vertex, ByteBuffer fragment,
          long layout, long pipeline) {
        void destroy(VkDevice device) {
            vkDestroyPipeline(device, pipeline, null);
            vkDestroyPipelineLayout(device, layout, null);
        }
    }

    // A handful of large shader binaries. Compare only matching variants, without hashing megabytes of SPIR-V.
    private Program take(long pass, Input input, int[] constants, ByteBuffer vertex, ByteBuffer fragment) {
        var idle = pipelineTarget.idlePrograms;
        synchronized (idle) {
            for (int i = 0; i < idle.size(); i++) {
                var p = idle.get(i);
                if (p.pass == pass && p.input == input && Arrays.equals(p.constants, constants)
                      && p.vertex.equals(vertex) && p.fragment.equals(fragment)) {
                    return idle.remove(i);
                }
            }
        }
        return null;
    }

    public VulkanMeshPass(VulkanDevice gpu, long cache, long renderPass, VulkanMaterials textures,
          ByteBuffer vertex, ByteBuffer fragment, boolean depthOnly) {
        this(gpu, cache, renderPass, textures, vertex, fragment, depthOnly, 0);
    }

    /** Set 1, when present, belongs to the current target and is rebound after a resize. */
    public VulkanMeshPass(VulkanDevice gpu, long cache, long renderPass, VulkanMaterials textures,
          ByteBuffer vertex, ByteBuffer fragment, boolean depthOnly, long snapshotLayout) {
        this(gpu, cache, renderPass, textures, vertex, fragment, depthOnly, snapshotLayout, Input.MESH);
    }

    /**
     * Camera depth uses the same cutouts and instance deformation as the shadow pass, with reversed depth. It stays
     * {@link #PREPASS_BIAS} behind the surface, so the first of coplanar surfaces wins the strict test of the color
     * pass, which writes the exact depth. Solid triangles need no fragment stage.
     */
    public static VulkanMeshPass prepass(VulkanDevice gpu, long cache, long renderPass, VulkanMaterials textures,
          ByteBuffer vertex, ByteBuffer fragment, int... constants) {
        return new VulkanMeshPass(gpu, cache, renderPass, textures, vertex, fragment, true, 0, Input.PREPASS, constants);
    }

    /** The exact camera depth that {@link #primed} compares with. */
    public static VulkanMeshPass exactDepth(VulkanDevice gpu, long cache, long renderPass, VulkanMaterials textures,
          ByteBuffer vertex, ByteBuffer fragment) {
        return new VulkanMeshPass(gpu, cache, renderPass, textures, vertex, fragment, true, 0, Input.EXACT_DEPTH);
    }

    /**
     * Surfaces with holes over their {@link #exactDepth}. They only compare with it, so the empty part of a leaf card
     * costs nothing and hides nothing. The last of coplanar surfaces shows. The fragment stage has to ask for early tests.
     */
    public static VulkanMeshPass primed(VulkanDevice gpu, long cache, long renderPass, VulkanMaterials textures,
          ByteBuffer vertex, ByteBuffer fragment, int... constants) {
        return new VulkanMeshPass(gpu, cache, renderPass, textures, vertex, fragment, false, 0, Input.PRIMED, constants);
    }

    /** Deformable meshes can specialize a shared program at pipeline creation. */
    public static VulkanMeshPass specialized(VulkanDevice gpu, long cache, long renderPass, VulkanMaterials textures,
          ByteBuffer vertex, ByteBuffer fragment, int... constants) {
        return new VulkanMeshPass(gpu, cache, renderPass, textures, vertex, fragment, false, 0, Input.MESH, constants);
    }

    /**
     * Rigid meshes skip the deformation column. Optional 32-bit fragment constants are in constant ID order. The pass
     * takes over a layout from {@link #rigidLayout}, so another thread can build it, even after the materials have closed.
     */
    public static VulkanMeshPass rigid(VulkanDevice gpu, long cache, long renderPass, VulkanMaterials textures, long layout,
          ByteBuffer vertex, ByteBuffer fragment, int... constants) {
        return new VulkanMeshPass(gpu, cache, renderPass, textures, layout, vertex, fragment, false, 0, Input.RIGID,
              constants);
    }

    public static long rigidLayout(VulkanDevice gpu, VulkanMaterials textures) {
        return createLayout(gpu.handle(), textures, textures.occlusionLayout(), false);
    }

    /** Whether SPIR-V decorates anything with {@link #RECORDS}. Decorations stand before the first function. */
    private static boolean readsRecords(ByteBuffer code) {
        final int header = 5 * Integer.BYTES, function = 54, decorate = 71, descriptorSet = 34;
        for (int at = code.position() + header; at < code.limit(); at += (code.getInt(at) >>> 16) * Integer.BYTES) {
            int operation = code.getInt(at) & 0xffff;
            if (operation == function) { break; }
            if (operation == decorate && code.getInt(at + 8) == descriptorSet && code.getInt(at + 12) == RECORDS) {
                return true;
            }
        }
        return false;
    }

    private static long createLayout(VkDevice device, VulkanMaterials textures, long set1Layout, boolean records) {
        // Nothing reads a set layout again once a pipeline layout is made of it.
        long recordLayout = records ? VulkanInstancePass.createLayout(device) : 0;
        try (var stack = MemoryStack.stackPush()) {
            var result = stack.mallocLong(1);
            var range = VkPushConstantRange.calloc(1, stack).stageFlags(PUSH_STAGES).size(CAMERA_BYTES);
            var sets = records ? stack.longs(textures.layout(),
                  set1Layout == 0 ? textures.occlusionLayout() : set1Layout, recordLayout)
                  : set1Layout == 0 ? stack.longs(textures.layout()) : stack.longs(textures.layout(), set1Layout);
            check(vkCreatePipelineLayout(device, VkPipelineLayoutCreateInfo.calloc(stack).sType$Default()
                  .pSetLayouts(sets).pPushConstantRanges(range), null, result), "Create mesh layout");
            return result.get(0);
        } finally {
            vkDestroyDescriptorSetLayout(device, recordLayout, null);
        }
    }

    /**
     * A surface with straight alpha and ordinary depth and ID writes. Fragment constant 0 selects blending.
     * Without independent blending the shader supplies an opaque fallback.
     */
    public static VulkanMeshPass coverage(VulkanDevice gpu, long cache, long renderPass, VulkanMaterials textures,
          ByteBuffer vertex, ByteBuffer fragment, long set1Layout) {
        return coverage(gpu, cache, renderPass, textures, vertex, fragment, set1Layout, false);
    }

    /** Fragment constant 1 tells the water shader that nothing it draws flows or falls. */
    public static VulkanMeshPass coverage(VulkanDevice gpu, long cache, long renderPass, VulkanMaterials textures,
          ByteBuffer vertex, ByteBuffer fragment, long set1Layout, boolean still) {
        boolean blend = gpu.independentBlend();
        return new VulkanMeshPass(gpu, cache, renderPass, textures, vertex, fragment, false, set1Layout,
              blend ? Input.COVERAGE : Input.MESH, blend ? VK_TRUE : VK_FALSE, still ? VK_TRUE : VK_FALSE);
    }

    /** Replay a material only on samples where its exact support survived cutouts and depth testing. */
    public static VulkanMeshPass coat(VulkanDevice gpu, long cache, long renderPass, VulkanMaterials textures,
          ByteBuffer vertex, ByteBuffer fragment) {
        return new VulkanMeshPass(gpu, cache, renderPass, textures, vertex, fragment, false, 0, Input.COAT,
              gpu.independentBlend() ? VK_TRUE : VK_FALSE);
    }

    /** Write color on or behind the existing surface without changing its reversed depth. */
    public static VulkanMeshPass behindSurface(VulkanDevice gpu, long cache, long renderPass, VulkanMaterials textures,
          ByteBuffer vertex, ByteBuffer fragment) {
        return new VulkanMeshPass(gpu, cache, renderPass, textures, vertex, fragment, false, 0, Input.MASK);
    }

    /** Treat each index as a separate triangle corner. Set 1 supplies the original vertex storage buffer. */
    public static VulkanMeshPass wireframe(VulkanDevice gpu, long cache, long renderPass, VulkanMaterials textures,
          ByteBuffer vertex, ByteBuffer fragment, long vertexLayout, int... constants) {
        if (vertexLayout == 0) { throw new IllegalArgumentException("Missing wireframe vertex layout"); }
        return new VulkanMeshPass(gpu, cache, renderPass, textures, vertex, fragment, false, vertexLayout,
              Input.WIREFRAME, constants);
    }

    /** All four instance columns are needed for tilted units. Their solid shadow uses only the vertex stage. */
    public static VulkanMeshPass units(VulkanDevice gpu, long cache, long renderPass, VulkanMaterials textures,
          ByteBuffer vertex, ByteBuffer fragment) {
        return new VulkanMeshPass(gpu, cache, renderPass, textures, vertex, fragment, fragment == null, 0, Input.UNIT);
    }

    /** Rigid pieces, each in its own pose, sharing the unit atlas and retaining geometry per command slot. */
    public static VulkanMeshPass fragments(VulkanDevice gpu, long cache, VulkanTarget target, VulkanMaterials textures,
          ByteBuffer vertex, ByteBuffer fragment) {
        return new VulkanMeshPass(gpu, cache, target.fragmentPass(), textures, vertex, fragment, false, 0, Input.FRAGMENTS);
    }

    /** Front surfaces in linear light, with the existing depth test and no depth or ID writes. */
    public static VulkanMeshPass translucent(VulkanDevice gpu, long cache, VulkanTarget target, VulkanMaterials textures,
          ByteBuffer vertex, ByteBuffer fragment) {
        return new VulkanMeshPass(gpu, cache, target.linePass(), textures, vertex, fragment, false, 0, Input.TRANSLUCENT);
    }

    /** One indexed model with position and normal, blended in linear light without touching IDs or depth. */
    public static VulkanMeshPass overlay(VulkanDevice gpu, long cache, VulkanTarget target, VulkanMaterials textures,
          ByteBuffer vertex, ByteBuffer fragment) {
        return new VulkanMeshPass(gpu, cache, target.uiPass(), textures, vertex, fragment, false, 0, Input.OVERLAY);
    }

    /** Position, normal and UV per vertex, with a root, seed and unsigned owner per instance. */
    public static VulkanMeshPass plants(VulkanDevice gpu, long cache, long renderPass, VulkanMaterials textures,
          ByteBuffer vertex, ByteBuffer fragment) {
        return new VulkanMeshPass(gpu, cache, renderPass, textures, vertex, fragment, false, 0, Input.PLANT);
    }

    /** A four-float template with a signed integer pair per instance. Set 1 supplies the sampled target. */
    public static VulkanMeshPass templates(VulkanDevice gpu, long cache, long renderPass, VulkanMaterials textures,
          ByteBuffer vertex, ByteBuffer fragment, long sampledLayout) {
        if (sampledLayout == 0) { throw new IllegalArgumentException("Missing sampled target layout"); }
        return new VulkanMeshPass(gpu, cache, renderPass, textures, vertex, fragment, false, sampledLayout, Input.TEMPLATE);
    }

    static VulkanMeshPass transmission(VulkanDevice gpu, long cache, long renderPass, VulkanMaterials textures,
          ByteBuffer vertex, ByteBuffer fragment) {
        return new VulkanMeshPass(gpu, cache, renderPass, textures, vertex, fragment, false, 0, Input.TRANSMISSION);
    }

    boolean wireframe() { return wireframe; }

    boolean readsRecords() { return records; }

    /** After {@link #bind}, for a pass that reads its records itself. */
    void bindRecords(VkCommandBuffer cmd, long set) {
        try (var stack = MemoryStack.stackPush()) {
            vkCmdBindDescriptorSets(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, layout, RECORDS, stack.longs(set), null);
        }
    }

    private VulkanMeshPass(VulkanDevice gpu, long cache, long renderPass, VulkanMaterials textures,
          ByteBuffer vertex, ByteBuffer fragment, boolean depthOnly, long set1Layout, Input input, int... constants) {
        this(gpu, cache, renderPass, textures, 0, vertex, fragment, depthOnly, set1Layout, input, constants);
    }

    /** Without a finished layout the materials must still be open. */
    private VulkanMeshPass(VulkanDevice gpu, long cache, long renderPass, VulkanMaterials textures, long finishedLayout,
          ByteBuffer vertex, ByteBuffer fragment, boolean depthOnly, long set1Layout, Input input, int... constants) {
        units = input == Input.UNIT || input == Input.FRAGMENTS;
        fragments = input == Input.FRAGMENTS ? new IdentityHashMap<>() : null;
        wireframe = input == Input.WIREFRAME;
        template = input == Input.TEMPLATE;
        overlay = input == Input.OVERLAY;
        receiver = !depthOnly && set1Layout == 0
              && (input == Input.MESH || input == Input.PRIMED
              || input == Input.COVERAGE || input == Input.RIGID);
        rated = input == Input.RIGID && gpu.shadingRates();
        records = readsRecords(vertex);
        // Only target-owned passes and fixed material/receiver layouts. External sets can change independently.
        pipelineTarget = !depthOnly && set1Layout == 0 && textures.pipelineTarget != null
              && textures.pipelineTarget.ownsMeshPass(gpu, renderPass)
              && vertex.isReadOnly() && fragment.isReadOnly() ? textures.pipelineTarget : null;
        if (receiver) { set1Layout = textures.occlusionLayout(); }
        materials = textures;
        device = gpu.handle();
        limit = gpu.indirectLimit();
        if (pipelineTarget != null) {
            reusable = take(renderPass, input, constants, vertex, fragment);
            if (reusable != null) {
                vkDestroyPipelineLayout(device, finishedLayout, null);
                layout = reusable.layout;
                pipeline = reusable.pipeline;
                return;
            }
        }
        layout = finishedLayout == 0 ? createLayout(device, textures, set1Layout, records) : finishedLayout;
        try (var stack = MemoryStack.stackPush()) {
            boolean solidDepth = depthOnly && input == Input.UNIT;
            var bindings = VkVertexInputBindingDescription.calloc(2, stack);
            bindings.get(0).binding(0).stride(wireframe ? Integer.BYTES : 16 * Float.BYTES)
                  .inputRate(VK_VERTEX_INPUT_RATE_VERTEX);
            bindings.get(1).binding(1).stride(INSTANCE_SIZE).inputRate(VK_VERTEX_INPUT_RATE_INSTANCE);
            int instance = wireframe ? 1 : 5;
            boolean cameraDepth = input == Input.PREPASS || input == Input.EXACT_DEPTH;
            boolean extra = units || input == Input.MESH || input == Input.PRIMED || cameraDepth || input == Input.MASK
                  || input == Input.WIREFRAME || input == Input.TRANSMISSION
                  || input == Input.COVERAGE || input == Input.TRANSLUCENT;
            var attributes = VkVertexInputAttributeDescription.calloc(instance + (extra ? 4 : 3), stack);
            attributes.get(0).binding(0).location(0).offset(0)
                  .format(wireframe ? VK_FORMAT_R32_UINT : VK_FORMAT_R32G32B32_SFLOAT);
            if (!wireframe) {
                attributes.get(1).binding(0).location(1).offset(12).format(VK_FORMAT_R32G32B32_SFLOAT);
                attributes.get(2).binding(0).location(2).offset(24).format(VK_FORMAT_R32G32_SFLOAT);
                attributes.get(3).binding(0).location(3).offset(32).format(VK_FORMAT_R32G32B32A32_SFLOAT);
                attributes.get(4).binding(0).location(4).offset(48).format(VK_FORMAT_R32G32B32A32_SFLOAT);
            }
            attributes.get(instance).binding(1).location(14).offset(0).format(VK_FORMAT_R32G32B32A32_SFLOAT);
            attributes.get(instance + 1).binding(1).location(15).offset(16).format(VK_FORMAT_R32G32B32A32_SFLOAT);
            attributes.get(instance + 2).binding(1).location(12).offset(48).format(VK_FORMAT_R32G32B32A32_SFLOAT);
            if (extra) {
                attributes.get(instance + 3).binding(1).location(13).offset(32).format(VK_FORMAT_R32G32B32A32_SFLOAT);
            }
            if (records) {
                bindings.limit(1);
                attributes.limit(instance);
            }
            if (overlay) {
                bindings.limit(1);
                attributes.limit(2);
            } else if (template) {
                bindings.get(0).stride(4 * Float.BYTES);
                attributes.get(0).format(VK_FORMAT_R32G32B32A32_SFLOAT);
                bindings.get(1).stride(2 * Integer.BYTES);
                attributes.get(1).binding(1).offset(0).format(VK_FORMAT_R32G32_SINT);
                attributes.limit(2);
            } else if (input == Input.PLANT) {
                bindings.get(0).stride(8 * Float.BYTES);
                bindings.get(1).stride(4 * Float.BYTES + Integer.BYTES);
                attributes.get(3).set(attributes.get(instance));
                attributes.get(4).binding(1).location(12).offset(4 * Float.BYTES).format(VK_FORMAT_R32_UINT);
                attributes.limit(5);
            } else if (solidDepth) {
                // Just the position and the four transform records.
                for (int i = 0; i < 4; i++) { attributes.get(i + 1).set(attributes.get(instance + i)); }
                attributes.limit(5);
            } else if (depthOnly) {
                // Depth passes omit normals.
                int last = attributes.limit() - 1;
                attributes.get(1).set(attributes.get(last));
                attributes.limit(last);
            }
            var inputs = VkPipelineVertexInputStateCreateInfo.calloc(stack).sType$Default()
                  .pVertexBindingDescriptions(bindings).pVertexAttributeDescriptions(attributes);
            var depth = VkPipelineDepthStencilStateCreateInfo.calloc(stack).sType$Default().depthTestEnable(true)
                  .depthWriteEnable(true).depthCompareOp(depthOnly && !cameraDepth
                        ? VK_COMPARE_OP_LESS : VK_COMPARE_OP_GREATER);
            if (input == Input.COAT) { depth.depthWriteEnable(false).depthCompareOp(VK_COMPARE_OP_EQUAL); }
            if (input == Input.MASK) { depth.depthWriteEnable(false).depthCompareOp(VK_COMPARE_OP_LESS_OR_EQUAL); }
            if (input == Input.PRIMED) { depth.depthWriteEnable(false).depthCompareOp(VK_COMPARE_OP_EQUAL); }
            boolean translucent = input == Input.TRANSLUCENT;
            if (translucent) { depth.depthWriteEnable(false).depthCompareOp(VK_COMPARE_OP_GREATER_OR_EQUAL); }
            if (overlay || input == Input.TRANSMISSION) { depth = null; }
            var outputs = depthOnly ? null : switch (input) {
                case OVERLAY, TRANSLUCENT, FRAGMENTS -> VulkanGraphicsPipeline.premultiplied(stack);
                case COAT -> gpu.independentBlend() ? VulkanGraphicsPipeline.coverage(stack)
                      : VulkanGraphicsPipeline.opaque(stack);
                case COVERAGE -> VulkanGraphicsPipeline.coverage(stack);
                case TRANSMISSION -> VkPipelineColorBlendAttachmentState.calloc(1, stack).colorWriteMask(7)
                      .blendEnable(true).srcColorBlendFactor(VK_BLEND_FACTOR_DST_COLOR).dstColorBlendFactor(VK_BLEND_FACTOR_ZERO);
                default -> VulkanGraphicsPipeline.opaque(stack);
            };
            pipeline = VulkanGraphicsPipeline.create(gpu, cache, renderPass, layout, vertex, fragment, inputs,
                  VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST, depth, outputs,
                  translucent ? VK_CULL_MODE_BACK_BIT : VK_CULL_MODE_NONE,
                  input == Input.PREPASS ? PREPASS_BIAS : 0f, rated, constants);
            if (pipelineTarget != null) {
                reusable = new Program(renderPass, input, constants.clone(),
                      vertex.asReadOnlyBuffer(), fragment.asReadOnlyBuffer(), layout, pipeline);
            }
        } catch (RuntimeException | Error failure) {
            close();
            throw failure;
        }
    }

    /** Borrowed material set bound by this pass. */
    public VulkanMaterials materials() { return materials; }

    public void bind(VkCommandBuffer cmd, int width, int height, float[] camera) {
        bind(cmd, width, height, camera, 0);
    }

    public void bind(VkCommandBuffer cmd, int width, int height, float[] camera, long set1) {
        if ((wireframe || template) && set1 == 0) { throw new IllegalArgumentException("Missing vertex set"); }
        bind(cmd, width, height, camera, units ? materials.unitSet() : materials.set(), set1);
    }

    public void bindWater(VkCommandBuffer cmd, int width, int height, float[] camera, long snapshot) {
        bind(cmd, width, height, camera, materials.waterSet(), snapshot);
    }

    /** Select another unit batch without changing the camera or the current render pass. */
    public void bindUnits(VkCommandBuffer cmd, int page) {
        try (var stack = MemoryStack.stackPush()) {
            vkCmdBindDescriptorSets(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, layout, 0,
                  stack.longs(materials.unitSet(page)), null);
        }
    }

    /**
     * Ground draws can use the otherwise idle impostor bindings for full-resolution surface detail. Where the card can,
     * coarse ones shade blocks of 2 by 2 pixels. Edges, depth and IDs stay those of each pixel.
     */
    public void bindGround(VkCommandBuffer cmd, int width, int height, float[] camera, boolean coarse) {
        bind(cmd, width, height, camera, materials.groundSet(), 0);
        if (!rated) { return; }
        int block = coarse ? 2 : 1;
        try (var stack = MemoryStack.stackPush()) {
            vkCmdSetFragmentShadingRateKHR(cmd, VkExtent2D.malloc(stack).set(block, block), stack.ints(
                  VK_FRAGMENT_SHADING_RATE_COMBINER_OP_KEEP_KHR, VK_FRAGMENT_SHADING_RATE_COMBINER_OP_KEEP_KHR));
        }
    }

    private void bind(VkCommandBuffer cmd, int width, int height, float[] camera, long set, long set1) {
        try (var stack = MemoryStack.stackPush()) {
            bindPipeline(cmd, width, height, set, set1, stack);
            push(cmd, camera, stack);
        }
    }

    private void bindPipeline(VkCommandBuffer cmd, int width, int height, long set, long set1, MemoryStack stack) {
        vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, pipeline);
        if (receiver) { set1 = materials.occlusionSet(); }
        var sets = set1 == 0 ? stack.longs(set) : stack.longs(set, set1);
        vkCmdBindDescriptorSets(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, layout, 0, sets, null);
        VulkanGraphicsPipeline.viewport(cmd, width, height, stack);
    }

    private void push(VkCommandBuffer cmd, float[] parameters, MemoryStack stack) {
        var values = stack.mallocFloat(CAMERA_BYTES / Float.BYTES);
        values.put(0, parameters, 0, values.capacity());
        vkCmdPushConstants(cmd, layout, PUSH_STAGES, 0, values);
    }

    /** Begin the transparent world pass. The caller records draws and ends the target. */
    public void beginTranslucent(VkCommandBuffer cmd, VulkanTarget target, float[] camera) {
        target.beginLines(cmd);
        bind(cmd, target.width(), target.height(), camera);
    }

    /** Return this command slot's mapped instance records. The caller fills them before submission. */
    public ByteBuffer beginFragments(VulkanDevice gpu, VkCommandBuffer cmd, VulkanTarget target, float[] camera,
          ByteBuffer data, long version, List<? extends Fragment> pieces) {
        var slot = fragments.computeIfAbsent(cmd, ignored -> new Pieces());
        int count = pieces.size();
        if (slot.version != version) {
            // Keep the frequently written transforms first, followed by static draw records and vertex data.
            boolean multi = count > 1 && limit > 1 && gpu.indirectFirstInstance();
            slot.commandOffset = multi ? count * INSTANCE_SIZE : 0;
            slot.vertexOffset = count * INSTANCE_SIZE + (multi ? count * VkDrawIndirectCommand.SIZEOF : 0);
            slot.buffer = VulkanBuffer.fit(gpu, slot.buffer, slot.vertexOffset + data.position(),
                  VK_BUFFER_USAGE_VERTEX_BUFFER_BIT | VK_BUFFER_USAGE_INDIRECT_BUFFER_BIT);
            var out = slot.buffer.mapped().clear();
            out.put(slot.vertexOffset, data, 0, data.position());
            if (multi) {
                out.position(slot.commandOffset);
                for (int i = 0; i < count; i++) {
                    var p = pieces.get(i);
                    out.putInt(p.count()).putInt(1).putInt(p.first()).putInt(i);
                }
            }
            slot.version = version;
        }
        try (var stack = MemoryStack.stackPush()) {
            target.beginFragments(cmd);
            bindPipeline(cmd, target.width(), target.height(), materials.unitSet(), 0, stack);
            push(cmd, camera, stack);
            vkCmdBindVertexBuffers(cmd, 0, stack.longs(slot.buffer.handle(), slot.buffer.handle()),
                  stack.longs(slot.vertexOffset, 0));
        }
        return slot.buffer.mapped().clear().limit(count * INSTANCE_SIZE);
    }

    /** Draw consecutive pieces from one texture page. Never reorder transparent fragments. */
    public int drawFragments(VkCommandBuffer cmd, List<? extends Fragment> pieces, int first, int end) {
        var slot = fragments.get(cmd);
        if (slot.commandOffset == 0 || end == first + 1) {
            for (int i = first; i < end; i++) {
                var p = pieces.get(i);
                vkCmdDraw(cmd, p.count(), 1, p.first(), i);
            }
            return end - first;
        }
        int calls = 0;
        while (first < end) {
            int count = Math.min(limit, end - first);
            long offset = slot.commandOffset + (long) first * VkDrawIndirectCommand.SIZEOF;
            vkCmdDrawIndirect(cmd, slot.buffer.handle(), offset, count, VkDrawIndirectCommand.SIZEOF);
            first += count;
            calls++;
        }
        return calls;
    }

    void beginOverlay(VkCommandBuffer cmd, VulkanTarget target, long buffer, long indices) {
        if (!overlay) { throw new IllegalStateException("Expected overlay pass"); }
        try (var stack = MemoryStack.stackPush()) {
            target.beginUi(cmd);
            bindPipeline(cmd, target.width(), target.height(), materials.set(), 0, stack);
            vkCmdBindIndexBuffer(cmd, buffer, indices, VK_INDEX_TYPE_UINT32);
            vkCmdBindVertexBuffers(cmd, 0, stack.longs(buffer), stack.longs(0));
        }
    }

    void drawOverlay(VkCommandBuffer cmd, int first, int count, int vertex, float[] parameters) {
        if (!overlay) { throw new IllegalStateException("Expected overlay pass"); }
        try (var stack = MemoryStack.stackPush()) {
            push(cmd, parameters, stack);
            vkCmdDrawIndexed(cmd, count, 1, first, vertex, 0);
        }
    }

    /**
     * Pass null for offsets when commands already carry firstInstance. Otherwise commands must carry zero and
     * each offset is the corresponding first instance in the compacted stream. No GPU counters cross to the CPU.
     */
    int draw(VkCommandBuffer cmd, long buffer, long mesh, long indices, long instances,
          long commands, int first, int end, int[] offsets) {
        if (template || overlay) { throw new IllegalStateException("Expected an instanced mesh pass"); }
        try (var stack = MemoryStack.stackPush()) {
            if (!wireframe) { vkCmdBindIndexBuffer(cmd, mesh, indices, VK_INDEX_TYPE_UINT32); }
            vkCmdBindVertexBuffers(cmd, 0, stack.longs(mesh, buffer), stack.longs(wireframe ? indices : 0, instances));
            var binding = stack.longs(buffer);
            var offset = stack.mallocLong(1);
            int calls = 0;
            while (first < end) {
                int draws = Math.min(limit, end - first);
                if (offsets != null) {
                    offset.put(0, instances + (long) offsets[first] * INSTANCE_SIZE);
                    vkCmdBindVertexBuffers(cmd, 1, binding, offset);
                    draws = 1;
                }
                long at = commands + (long) first * COMMAND_SIZE;
                if (wireframe) {
                    // The non-indexed commands use four words with one padding word for the shared cull pass.
                    vkCmdDrawIndirect(cmd, buffer, at, draws, COMMAND_SIZE);
                } else {
                    vkCmdDrawIndexedIndirect(cmd, buffer, at, draws, COMMAND_SIZE);
                }
                first += draws;
                calls++;
            }
            return calls;
        }
    }

    @Override
    public void close() {
        if (fragments != null) { fragments.values().forEach(Pieces::close); }
        if (reusable == null) {
            vkDestroyPipeline(device, pipeline, null);
            vkDestroyPipelineLayout(device, layout, null);
        } else {
            var idle = pipelineTarget.idlePrograms;
            synchronized (idle) { idle.add(reusable); }
            reusable = null;
        }
        pipeline = layout = 0;
    }
}
