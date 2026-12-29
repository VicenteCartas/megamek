/* Copyright (C) 2026 The MegaMek Team. SPDX-License-Identifier: GPL-3.0-or-later */
package megamek.client.ui.clientGUI.boardview.gpu;

import static org.lwjgl.vulkan.VK11.VK_BUFFER_USAGE_TRANSFER_DST_BIT;

import java.io.IOException;
import java.nio.ByteBuffer;

import megamek.common.Hex;
import megamek.common.board.Board;
import megamek.common.board.Coords;
import org.megamek.render.vulkan.VulkanBuffer;
import org.megamek.render.vulkan.VulkanTarget;

/** Compare interiors of broad plateaus so the basins, plain and cyan colonies cannot collapse to one material. */
final class VulkanFungalGroundCheck {
    private static final int WIDTH = 960, HEIGHT = 420, STRIP = 5;

    static void verify(String device, boolean offsets) throws IOException {
        var board = Board.createEmptyBoard(3 * STRIP, 7);
        for (int x = 0; x < board.getWidth(); x++) {
            for (int y = 0; y < board.getHeight(); y++) {
                board.setHex(x, y, new Hex(x / STRIP - 1, "", "fungus"));
            }
        }
        var scene = GpuEditorTerrainPreviews.scene(board);
        var camera = new BoardCamera();
        camera.resize(WIDTH, HEIGHT);
        camera.setPerspective(false);
        camera.setIsometric(false);
        camera.camera.zoom = BoardGeometry.width() / 80;
        camera.center(BoardGeometry.center(new Coords(7, 3), 0));
        var light = new BoardAtmosphere.Settings(13, 0, 0, 2, 0, 0);
        VulkanBoardSession.run(device, null, VulkanTarget.Mode.READBACK, camera,
              ignored -> new VulkanScene.Load(scene, camera, light).build(), false, offsets, null, view -> {
                  view.board().setGrass(false, 1);
                  try (var buffer = new VulkanBuffer(view.gpu(), view.target().readbackBytes(),
                        VK_BUFFER_USAGE_TRANSFER_DST_BIT, true)) {
                      for (var look : BoardLook.values()) {
                          view.board().look(look);
                          for (int hour : new int[] { 13, 0 }) {
                              view.board().atmosphere(new BoardAtmosphere.Settings(hour, 0, 0, 2, 0, 0));
                              var pixels = VulkanBoardPreview.render(view.board(), view.target(), view.commands(),
                                    buffer, 0);
                              verifyLayers(scene, pixels, hour);
                          }
                      }
                  }
                  return false;
              });
        System.out.println("Verified fungal basins, level ground and raised crust by day and night in both looks");
    }

    private static void verifyLayers(BoardScene scene, ByteBuffer pixels, int hour) {
        int[] samples = new int[3], cool = new int[3], cyan = new int[3];
        long[][] sums = new long[3][3];
        for (int i = 0; i < WIDTH * HEIGHT; i++) {
            int id = pixels.getInt(4 * (WIDTH * HEIGHT + i));
            if (id == 0) { continue; }
            int column = (id - 1) / scene.height();
            if (column % STRIP == 0 || column % STRIP == STRIP - 1) { continue; }
            int band = column / STRIP;
            samples[band]++;
            int r = pixels.get(4 * i) & 255;
            int g = pixels.get(4 * i + 1) & 255;
            int b = pixels.get(4 * i + 2) & 255;
            sums[band][0] += r;
            sums[band][1] += g;
            sums[band][2] += b;
            if (b > r + 18) { cool[band]++; }
            if (g > r + 14 && b > r + 22) { cyan[band]++; }
        }
        for (int count : samples) {
            if (count < 20000) { throw new AssertionError("Missing fungal plateau"); }
        }
        if (hour == 0) {
            // The moon's light is blue itself. Compare the felt and the crust with the level ground between them.
            float felt = ratio(sums[0], 2) / ratio(sums[1], 2);
            float crust = ratio(sums[2], 1) / ratio(sums[1], 1);
            if (felt > .98f || crust < 1.1f) {
                throw new AssertionError("Fungal cover by night, felt " + felt + " as blue and crust " + crust
                      + " as green as level ground");
            }
            return;
        }
        // The sunken felt is plum. Pale blue lichen is common on level ground, and only the raised crust turns
        // cyan. Allow for filtering and GPU differences.
        float low = (float) cool[0] / samples[0];
        float mid = (float) cool[1] / samples[1];
        float plain = (float) cyan[1] / samples[1];
        float high = (float) cyan[2] / samples[2];
        if (low > .10f || mid < low + .15f || high < plain + .30f) {
            throw new AssertionError("Fungal cover at " + hour + "h, blue shares " + low + ", " + mid
                  + ", cyan shares " + plain + ", " + high);
        }
    }

    private static float ratio(long[] sums, int channel) { return (float) sums[channel] / sums[0]; }
}
