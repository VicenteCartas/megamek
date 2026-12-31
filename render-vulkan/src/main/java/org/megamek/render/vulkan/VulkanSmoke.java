/* Copyright (C) 2026 The MegaMek Team. SPDX-License-Identifier: GPL-3.0-or-later */
package org.megamek.render.vulkan;

import static org.lwjgl.vulkan.VK11.*;
import static org.megamek.render.vulkan.VulkanDevice.check;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.IdentityHashMap;
import java.util.stream.IntStream;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;

/**
 * Clouds of smoke, dust and fire played from recorded flows. Each frame every cloud's present shape and light are worked
 * out on the graphics card in its slot of two small volumes; one pass at a fraction of the resolution then looks through
 * all of them, and a last one lays the result over the scene.
 */
public final class VulkanSmoke implements AutoCloseable {
    public static final int FLOATS = 52, HEADER = 44, MAX_CLOUDS = 16, BOMBLETS = 480;
    /** Cells of the live volumes (GpuBlastClouds deals out their slots) and pixels of a recorded layer. */
    public static final int WIDTH = 256, DEPTH = 152, SIDE = 960, SOILS = 96;
    private static final int LIST = HEADER + MAX_CLOUDS * FLOATS, GROUND = 4 * (LIST + 4 * BOMBLETS), DETAIL = 128, FLOW = 32, PUSH = 32, FIELD = 12, SOIL = 13;
    private static final int[] TYPES = {
          VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER,
          VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER,
          VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE,
          VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE,
          VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER };
    private static final int COMPUTE = VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, SHADER = VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT;

    /** The recorded moments: BC4 layers of tiles (density, then dust and heat where they matter) and a small table of speeds each. */
    public record Recording(int layers, int moments, ByteBuffer blocks, ByteBuffer flow) { }

    private final class Slot implements AutoCloseable {
        final VulkanBuffer data = new VulkanBuffer(gpu, GROUND + 8 * SOILS * SOILS,
              VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK_BUFFER_USAGE_TRANSFER_SRC_BIT, true);
        long set;
        VulkanImage depth, seen;
        boolean shaded;
        @Override public void close() { data.close(); }
    }

    private final VulkanDevice gpu;
    private final VkDevice device;
    private final VulkanVolumes volumes;
    private final IdentityHashMap<VkCommandBuffer, Slot> slots = new IdentityHashMap<>();
    private final VulkanImage moments, flow, live, light, detail, soil;
    private long layout, pool, drawLayout, drawSet, linear, tiling, nearest, pipelineLayout, drawPipelineLayout;
    private long fill, shine, noise, march, shade, draw;
    private VulkanImage seen, distance;
    private final int finest;
    private int width, height;

    public VulkanSmoke(VulkanDevice gpu, long cache, VulkanTarget target, VulkanVolumes volumes, int finest, Recording recording,
          ByteBuffer noiseCode, ByteBuffer fillCode, ByteBuffer lightCode, ByteBuffer marchCode, ByteBuffer shadeCode, ByteBuffer vertex, ByteBuffer fragment) {
        this.gpu = gpu;
        this.volumes = volumes;
        this.finest = finest;
        device = gpu.handle();
        moments = VulkanImage.materialArray(gpu, SIDE, SIDE, 1, recording.layers, gpu.bc4() ? VK_FORMAT_BC4_UNORM_BLOCK : VK_FORMAT_R8_UNORM);
        var blocks = gpu.bc4() ? recording.blocks : unpacked(recording.blocks);
        flow = VulkanImage.materialArray(gpu, FLOW, FLOW, 1, recording.moments, VK_FORMAT_R8G8_UNORM);
        live = VulkanImage.volume(gpu, WIDTH, WIDTH, DEPTH);
        light = VulkanImage.volume(gpu, WIDTH / 2, WIDTH / 2, DEPTH / 2);
        detail = VulkanImage.volume(gpu, DETAIL, DETAIL, DETAIL);
        soil = new VulkanImage(gpu, SOILS, 2 * SOILS, VK_FORMAT_R8G8B8A8_UNORM, VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK_IMAGE_USAGE_SAMPLED_BIT, VK_IMAGE_ASPECT_COLOR_BIT);
        try (var stack = MemoryStack.stackPush()) {
            var result = stack.mallocLong(1);
            linear = sampler(stack, VK_FILTER_LINEAR, VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE);
            tiling = sampler(stack, VK_FILTER_LINEAR, VK_SAMPLER_ADDRESS_MODE_REPEAT);
            nearest = sampler(stack, VK_FILTER_NEAREST, VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE);
            var bindings = VkDescriptorSetLayoutBinding.calloc(TYPES.length, stack);
            for (int i = 0; i < TYPES.length; i++) {
                bindings.get(i).binding(i).descriptorType(TYPES[i]).descriptorCount(1).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT);
            }
            check(vkCreateDescriptorSetLayout(device, VkDescriptorSetLayoutCreateInfo.calloc(stack).sType$Default().pBindings(bindings), null, result), "Create smoke layout");
            layout = result.get(0);
            var drawn = VkDescriptorSetLayoutBinding.calloc(2, stack);
            for (int i = 0; i < 2; i++) {
                drawn.get(i).binding(i).descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(1).stageFlags(VK_SHADER_STAGE_FRAGMENT_BIT);
            }
            check(vkCreateDescriptorSetLayout(device, VkDescriptorSetLayoutCreateInfo.calloc(stack).sType$Default().pBindings(drawn), null, result), "Create smoke draw layout");
            drawLayout = result.get(0);
            // A board has two or three command slots, a preview one.
            int most = 4;
            var sizes = VkDescriptorPoolSize.calloc(3, stack);
            sizes.get(0).type(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).descriptorCount(most);
            sizes.get(1).type(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(7 * most + 2);
            sizes.get(2).type(VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).descriptorCount(6 * most);
            check(vkCreateDescriptorPool(device, VkDescriptorPoolCreateInfo.calloc(stack).sType$Default().maxSets(most + 1).pPoolSizes(sizes), null, result), "Create smoke pool");
            pool = result.get(0);
            check(vkAllocateDescriptorSets(device, VkDescriptorSetAllocateInfo.calloc(stack).sType$Default().descriptorPool(pool).pSetLayouts(stack.longs(drawLayout)), result), "Allocate smoke descriptors");
            drawSet = result.get(0);
            check(vkCreatePipelineLayout(device, VkPipelineLayoutCreateInfo.calloc(stack).sType$Default().pSetLayouts(stack.longs(layout))
                  .pPushConstantRanges(VkPushConstantRange.calloc(1, stack).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT).size(PUSH)), null, result), "Create smoke pipeline layout");
            pipelineLayout = result.get(0);
            check(vkCreatePipelineLayout(device, VkPipelineLayoutCreateInfo.calloc(stack).sType$Default().pSetLayouts(stack.longs(volumes.layout(), drawLayout))
                  .pPushConstantRanges(VkPushConstantRange.calloc(1, stack).stageFlags(VK_SHADER_STAGE_FRAGMENT_BIT).size(96)), null, result), "Create smoke draw pipeline layout");
            drawPipelineLayout = result.get(0);
            noise = VulkanDevice.computePipeline(device, cache, pipelineLayout, noiseCode);
            fill = VulkanDevice.computePipeline(device, cache, pipelineLayout, fillCode);
            shine = VulkanDevice.computePipeline(device, cache, pipelineLayout, lightCode);
            shade = VulkanDevice.computePipeline(device, cache, pipelineLayout, shadeCode);
            march = VulkanDevice.computePipeline(device, cache, pipelineLayout, marchCode);
            draw = VulkanGraphicsPipeline.create(gpu, cache, target.effectPass(), drawPipelineLayout, vertex, fragment,
                  VkPipelineVertexInputStateCreateInfo.calloc(stack).sType$Default(), VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST,
                  VkPipelineDepthStencilStateCreateInfo.calloc(stack).sType$Default(), VulkanGraphicsPipeline.premultiplied(stack, 2));
            try (var commands = new VulkanCommands(gpu);
                  var staging = new VulkanBuffer(gpu, blocks.remaining() + recording.flow.remaining(), VK_BUFFER_USAGE_TRANSFER_SRC_BIT, true)) {
                staging.mapped().put(blocks.duplicate()).put(recording.flow.duplicate());
                var cmd = commands.begin();
                moments.copy(stack, cmd, staging.handle(), 0);
                flow.copy(stack, cmd, staging.handle(), blocks.remaining());
                for (var image : new VulkanImage[] { live, light, detail }) { general(cmd, stack, image); }
                // Made now: the first blast must not wait for them.
                fit(cmd, stack, target);
                var slot = slot(cmd, stack, null);
                bind(cmd, stack, noise, slot.set);
                vkCmdDispatch(cmd, DETAIL / 8, DETAIL / 8, DETAIL / 8);
                barrier(cmd, stack, COMPUTE);
                commands.submit();
                commands.await();
                slots.remove(cmd).close();
            }
        } catch (RuntimeException | Error failure) {
            close();
            throw failure;
        }
    }

    /** BC4 blocks as plain bytes, for a card that cannot read them. */
    private static ByteBuffer unpacked(ByteBuffer blocks) {
        var from = blocks.duplicate().order(ByteOrder.LITTLE_ENDIAN);
        int start = from.position(), size = SIDE * SIDE, layers = from.remaining() * 2 / size;
        var out = ByteBuffer.allocateDirect(layers * size);
        IntStream.range(0, layers * size / 16).parallel().forEach(i -> {
            long block = from.getLong(start + i * 8);
            int high = (int) (block & 255), low = (int) (block >> 8 & 255), n = i % (size / 16);
            int at = i / (size / 16) * size + n / (SIDE / 4) * 4 * SIDE + n % (SIDE / 4) * 4;
            for (int k = 0; k < 16; k++) {
                int code = (int) (block >> 16 + 3 * k & 7), share = code == 0 ? 7 : code == 1 ? 0 : 8 - code;
                out.put(at + k / 4 * SIDE + k % 4, (byte) ((high * share + low * (7 - share) + 3) / 7));
            }
        });
        return out;
    }

    private long sampler(MemoryStack stack, int filter, int address) {
        var result = stack.mallocLong(1);
        check(vkCreateSampler(device, VkSamplerCreateInfo.calloc(stack).sType$Default().minFilter(filter).magFilter(filter)
              .addressModeU(address).addressModeV(address).addressModeW(address), null, result), "Create smoke sampler");
        return result.get(0);
    }

    /** These images are written and read by compute alone, so they rest in the general layout. */
    private static void general(VkCommandBuffer cmd, MemoryStack stack, VulkanImage image) {
        var change = VkImageMemoryBarrier.calloc(1, stack).sType$Default().image(image.handle())
              .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED).dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
              .oldLayout(VK_IMAGE_LAYOUT_UNDEFINED).newLayout(VK_IMAGE_LAYOUT_GENERAL).dstAccessMask(SHADER);
        change.subresourceRange().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(1);
        vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, COMPUTE, 0, null, null, change);
    }

    private static void barrier(VkCommandBuffer cmd, MemoryStack stack, int to) {
        vkCmdPipelineBarrier(cmd, COMPUTE, to, 0, VkMemoryBarrier.calloc(1, stack).sType$Default()
              .srcAccessMask(VK_ACCESS_SHADER_WRITE_BIT).dstAccessMask(SHADER), null, null);
    }

    private void bind(VkCommandBuffer cmd, MemoryStack stack, long pipeline, long set) {
        vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, pipeline);
        vkCmdBindDescriptorSets(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, pipelineLayout, 0, stack.longs(set), null);
    }

    private Slot slot(VkCommandBuffer cmd, MemoryStack stack, VulkanTarget target) {
        var slot = slots.get(cmd);
        if (slot == null) {
            slot = new Slot();
            slots.put(cmd, slot);
            var result = stack.mallocLong(1);
            check(vkAllocateDescriptorSets(device, VkDescriptorSetAllocateInfo.calloc(stack).sType$Default().descriptorPool(pool).pSetLayouts(stack.longs(layout)), result), "Allocate smoke descriptors");
            slot.set = result.get(0);
            var writes = VkWriteDescriptorSet.calloc(10, stack);
            writes.get(0).pBufferInfo(VkDescriptorBufferInfo.calloc(1, stack).buffer(slot.data.handle()).range(VK_WHOLE_SIZE));
            int read = VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, general = VK_IMAGE_LAYOUT_GENERAL;
            image(stack, writes.get(1), moments.view(), linear, read);
            image(stack, writes.get(2), flow.view(), linear, read);
            image(stack, writes.get(3), live.view(), 0, general);
            image(stack, writes.get(4), light.view(), 0, general);
            image(stack, writes.get(5), live.view(), linear, general);
            image(stack, writes.get(6), light.view(), linear, general);
            image(stack, writes.get(7), detail.view(), tiling, general);
            image(stack, writes.get(8), detail.view(), 0, general);
            image(stack, writes.get(9), soil.view(), linear, read);
            for (int i = 0; i < 10; i++) {
                int binding = i < 9 ? i : SOIL;
                writes.get(i).sType$Default().dstSet(slot.set).dstBinding(binding).descriptorCount(1).descriptorType(TYPES[binding]);
            }
            vkUpdateDescriptorSets(device, writes, null);
        }
        if (target != null && (slot.depth != target.depth() || slot.seen != seen)) {
            slot.depth = target.depth();
            slot.seen = seen;
            var writes = VkWriteDescriptorSet.calloc(3, stack);
            image(stack, writes.get(0), slot.depth.view(), nearest, VK_IMAGE_LAYOUT_DEPTH_STENCIL_READ_ONLY_OPTIMAL);
            image(stack, writes.get(1), seen.view(), 0, VK_IMAGE_LAYOUT_GENERAL);
            image(stack, writes.get(2), distance.view(), 0, VK_IMAGE_LAYOUT_GENERAL);
            for (int i = 0; i < 3; i++) { writes.get(i).sType$Default().dstSet(slot.set).dstBinding(9 + i).descriptorCount(1).descriptorType(TYPES[9 + i]); }
            vkUpdateDescriptorSets(device, writes, null);
        }
        return slot;
    }

    private static void image(MemoryStack stack, VkWriteDescriptorSet write, long view, long sampler, int layout) {
        write.pImageInfo(VkDescriptorImageInfo.calloc(1, stack).imageView(view).sampler(sampler).imageLayout(layout));
    }

    /** The images hold the finest view of the clouds; a coarser one uses their corner. A resize retires every command that used them. */
    private void fit(VkCommandBuffer cmd, MemoryStack stack, VulkanTarget target) {
        int w = (target.width() + finest - 1) / finest, h = (target.height() + finest - 1) / finest;
        if (w == width && h == height) { return; }
        if (seen != null) {
            synchronized (gpu.queue()) { check(vkQueueWaitIdle(gpu.queue()), "Drain the clouds' views"); }
            seen.close();
            distance.close();
        }
        int usage = VK_IMAGE_USAGE_STORAGE_BIT | VK_IMAGE_USAGE_SAMPLED_BIT;
        seen = new VulkanImage(gpu, w, h, VK_FORMAT_R16G16B16A16_SFLOAT, usage, VK_IMAGE_ASPECT_COLOR_BIT);
        distance = new VulkanImage(gpu, w, h, VK_FORMAT_R32_SFLOAT, usage, VK_IMAGE_ASPECT_COLOR_BIT);
        general(cmd, stack, seen);
        general(cmd, stack, distance);
        var writes = VkWriteDescriptorSet.calloc(2, stack);
        image(stack, writes.get(0), seen.view(), linear, VK_IMAGE_LAYOUT_GENERAL);
        image(stack, writes.get(1), distance.view(), nearest, VK_IMAGE_LAYOUT_GENERAL);
        for (int i = 0; i < 2; i++) { writes.get(i).sType$Default().dstSet(drawSet).dstBinding(i).descriptorCount(1).descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER); }
        vkUpdateDescriptorSets(device, writes, null);
        width = w;
        height = h;
    }

    /**
     * Work out the shape and light of this frame's clouds, before anything they shade is drawn. data holds the header (pixel
     * to world, sun, sky and ground light, place of the ground map), FLOATS for each of MAX_CLOUDS and the bomblets
     * of the carpets among them, four values each; soils the colours of the dust the ground gives, where they have changed.
     */
    public void prepare(VkCommandBuffer cmd, float[] data, int count, int bomblets, ByteBuffer soils) {
        try (var stack = MemoryStack.stackPush()) {
            var slot = slot(cmd, stack, null);
            var record = slot.data.mapped().asFloatBuffer();
            record.put(data, 0, HEADER + count * FLOATS).put(LIST, data, LIST, 4 * bomblets);
            if (soils != null) {
                slot.data.mapped().put(GROUND, soils, 0, soils.remaining());
                // The image's own barriers know the fragment stage alone.
                vkCmdPipelineBarrier(cmd, COMPUTE, VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT, 0, null, null, null);
                soil.copy(stack, cmd, slot.data.handle(), GROUND);
                vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT, COMPUTE, 0, VkMemoryBarrier.calloc(1, stack).sType$Default()
                      .srcAccessMask(VK_ACCESS_SHADER_READ_BIT).dstAccessMask(VK_ACCESS_SHADER_READ_BIT), null, null);
            }
            // The last frame may still read the volumes.
            barrier(cmd, stack, COMPUTE);
            for (int pass = 0; pass < 2; pass++) {
                bind(cmd, stack, pass == 0 ? fill : shine, slot.set);
                for (int i = 0; i < count; i++) {
                    int size = HEADER + i * FLOATS + 12, cell = 8 * (pass + 1);
                    vkCmdPushConstants(cmd, pipelineLayout, VK_SHADER_STAGE_COMPUTE_BIT, 0, stack.ints(i));
                    vkCmdDispatch(cmd, groups(data[size], cell), groups(data[size + 1], cell), groups(data[size + 2], cell));
                }
                barrier(cmd, stack, COMPUTE);
            }
        }
    }

    /** Lay the clouds' shadow into the weather's map of sunlight: its bounds, the light's slope and the height it stands for. */
    public void shade(VkCommandBuffer cmd, VulkanCloudField field, float[] map) {
        try (var stack = MemoryStack.stackPush()) {
            var slot = slot(cmd, stack, null);
            if (!slot.shaded) {
                slot.shaded = true;
                var write = VkWriteDescriptorSet.calloc(1, stack);
                image(stack, write.get(0), field.base(), 0, VK_IMAGE_LAYOUT_GENERAL);
                write.sType$Default().dstSet(slot.set).dstBinding(FIELD).descriptorCount(1).descriptorType(TYPES[FIELD]);
                vkUpdateDescriptorSets(device, write, null);
            }
            field.edit(cmd, stack, true);
            bind(cmd, stack, shade, slot.set);
            vkCmdPushConstants(cmd, pipelineLayout, VK_SHADER_STAGE_COMPUTE_BIT, 0, stack.floats(map));
            vkCmdDispatch(cmd, field.groups(), field.groups(), 1);
            field.edit(cmd, stack, false);
        }
    }

    /** The host writes the camera of the frame being recorded; the shaders read it once the frame is submitted. */
    public void camera(VkCommandBuffer cmd, float[] data) { slots.get(cmd).data.mapped().asFloatBuffer().put(data, 0, 16); }

    /**
     * Draw the prepared clouds within the rectangle that bounds them on the target, in its pixels: one ray of so many steps
     * for each block of pixels, no smaller than the finest, spread over them with taps by taps of its neighbours.
     */
    public void draw(VkCommandBuffer cmd, VulkanTarget target, float[] data, int x, int y, int right, int bottom,
          int block, int steps, float fine, int taps) {
        if (right <= x || bottom <= y) { return; }
        try (var stack = MemoryStack.stackPush()) {
            fit(cmd, stack, target);
            var slot = slot(cmd, stack, target);
            barrier(cmd, stack, COMPUTE);
            int x0 = Math.max(0, x / block - 1) & ~7, y0 = Math.max(0, y / block - 1) & ~7;
            int x1 = Math.min((target.width() + block - 1) / block, right / block + 2), y1 = Math.min((target.height() + block - 1) / block, bottom / block + 2);
            VulkanVolumes.readDepth(cmd, stack, target.depth(), true);
            bind(cmd, stack, march, slot.set);
            var push = stack.malloc(PUSH).putInt(x0).putInt(y0).putInt(x1).putInt(y1).putInt(block).putInt(steps).putFloat(fine).putInt(0).flip();
            vkCmdPushConstants(cmd, pipelineLayout, VK_SHADER_STAGE_COMPUTE_BIT, 0, push);
            vkCmdDispatch(cmd, (x1 - x0 + 7) / 8, (y1 - y0 + 7) / 8, 1);
            barrier(cmd, stack, VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT);
            VulkanVolumes.readDepth(cmd, stack, target.depth(), false);
            target.beginEffects(cmd);
            vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, draw);
            VulkanGraphicsPipeline.viewport(cmd, target.width(), target.height(), stack);
            var scissor = VkRect2D.calloc(1, stack);
            scissor.offset().set(x0 * block, y0 * block);
            scissor.extent().set(Math.min(target.width(), x1 * block) - x0 * block, Math.min(target.height(), y1 * block) - y0 * block);
            vkCmdSetScissor(cmd, 0, scissor);
            vkCmdBindDescriptorSets(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, drawPipelineLayout, 0, stack.longs(volumes.descriptors(target, stack), drawSet), null);
            var pixel = stack.malloc(96);
            for (int i = 0; i < 16; i++) { pixel.putFloat(data[i]); }
            pixel.putInt(x0).putInt(y0).putInt(x1 - 1).putInt(y1 - 1).putFloat(block).putFloat(data[HEADER + 3]).putInt(taps);
            pixel.position(0);
            vkCmdPushConstants(cmd, drawPipelineLayout, VK_SHADER_STAGE_FRAGMENT_BIT, 0, pixel);
            vkCmdDraw(cmd, 3, 1, 0, 0);
            target.end(cmd);
        }
    }

    private static int groups(float cells, int cell) { return ((int) cells + cell - 1) / cell; }

    /** Close while earlier frames may still draw with it. */
    public void retire() {
        synchronized (gpu.queue()) { check(vkQueueWaitIdle(gpu.queue()), "Finish the frames with these clouds"); }
        close();
    }

    @Override
    public void close() {
        slots.values().forEach(Slot::close);
        for (long pipeline : new long[] { noise, fill, shine, march, shade, draw }) { vkDestroyPipeline(device, pipeline, null); }
        vkDestroyPipelineLayout(device, pipelineLayout, null);
        vkDestroyPipelineLayout(device, drawPipelineLayout, null);
        vkDestroyDescriptorPool(device, pool, null);
        vkDestroyDescriptorSetLayout(device, layout, null);
        vkDestroyDescriptorSetLayout(device, drawLayout, null);
        for (long sampler : new long[] { linear, tiling, nearest }) { vkDestroySampler(device, sampler, null); }
        for (var image : new VulkanImage[] { moments, flow, live, light, detail, soil, seen, distance }) { if (image != null) { image.close(); } }
    }
}
