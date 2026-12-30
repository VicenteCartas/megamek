/* Copyright (C) 2026 The MegaMek Team. SPDX-License-Identifier: GPL-3.0-or-later */
package megamek.client.ui.clientGUI.boardview.gpu;

import static org.lwjgl.vulkan.VK11.VK_BUFFER_USAGE_TRANSFER_DST_BIT;

import java.io.IOException;
import java.util.List;
import java.util.UUID;

import megamek.common.Hex;
import megamek.common.NuclearDetonation;
import megamek.common.board.Board;
import megamek.common.board.Coords;
import org.megamek.render.math.Vector3;
import org.megamek.render.vulkan.VulkanBuffer;
import org.megamek.render.vulkan.VulkanTarget;

/** A view at rest reads its ground back (VulkanGroundStore). It must show a changed hex, a new crater, another look,
 * rain and the scorch behind a blast's front at once. The Tactical View must show the first two, and has no weather. */
final class VulkanGroundStoreCheck {
    private static final int WIDTH = 960, HEIGHT = 540;
    private static final Coords AT = new Coords(4, 4), BESIDE = AT.translated(0);

    static void verify(String device, boolean offsets) throws IOException {
        // Medium stores the ground with the shader for simple light, High with the full one.
        for (var preset : new BoardSwitches.Preset[] { BoardSwitches.Preset.HIGH, BoardSwitches.Preset.MEDIUM }) {
            var switches = BoardSwitches.of(preset);
            verify(device, offsets, switches, new Hex(0), new Hex(1));
            // A board with lava crust keeps more of each pixel.
            verify(device, offsets, switches, new Hex(0), new Hex(0, "magma:1", ""), new Hex(0), new Hex(1, "magma:1", ""));
        }
        System.out.println("Verified changed hexes, craters, both looks, rain and a blast's scorch, on lava and from above too, under a view that reads its ground back");
    }

    /** One hex becomes the next of these. Craters strike beside it, because crust shows none, and then a blast on it. */
    private static void verify(String device, boolean offsets, BoardSwitches switches, Hex... hexes) throws IOException {
        var scenes = new BoardScene[hexes.length];
        for (int i = 0; i < scenes.length; i++) {
            var board = Board.createEmptyBoard(9, 9);
            board.setHex(AT, hexes[i]);
            scenes[i] = GpuEditorTerrainPreviews.scene(board);
        }
        var camera = new BoardCamera();
        camera.resize(WIDTH, HEIGHT);
        camera.setPerspective(false);
        camera.setIsometric(true);
        camera.camera.zoom = 3 * BoardGeometry.width() / WIDTH;
        camera.center(BoardGeometry.center(AT, 0));
        var light = new BoardAtmosphere.Settings(13, 0, 0, 2, 0, 0);
        var rain = new BoardAtmosphere.Settings(13, 0, 0, 2, 0, 0, new BoardAtmosphere.Effects(.8f, 0, 0, 0, 0, 0, 0));
        int[][] shown = new int[2][];
        int[] at = { 0 };
        VulkanBoardSession.run(device, null, VulkanTarget.Mode.READBACK, camera,
              ignored -> new VulkanScene.Load(BoardScene.Landscape.of(scenes[at[0]], light, null), camera,
                    light, null, false, switches, false).build(), false, offsets,
              UnitDisplayMode.DEFAULT, view -> {
                  try (var buffer = new VulkanBuffer(view.gpu(), view.target().readbackBytes(),
                        VK_BUFFER_USAGE_TRANSFER_DST_BIT, true)) {
                      view.board().look(BoardLook.NEUTRAL);
                      compareViews(view, buffer, camera, shown, "changed hex");
                      if (++at[0] < scenes.length) { return true; }
                      // The second only deepens the first, which changes the layers and none of the settings.
                      for (float crater : new float[] { 3, 9, 15 }) {
                          view.board().damage().scorch(new GpuGroundDamage.Scorch(BoardGeometry.center(BESIDE, 0),
                                BoardRelief.metres(12), BoardRelief.metres(crater), Vector3.Zero));
                          compareViews(view, buffer, camera, shown, "crater of " + crater + " m");
                          if (crater == 9) {
                              view.board().look(BoardLook.CINEMATIC);
                              shown[0] = compare(view, buffer, camera, shown[0], "change of the look");
                          }
                      }
                      view.board().atmosphere(rain);
                      int[] wet = compare(view, buffer, camera, shown[0], "shower");
                      view.board().atmosphere(light);
                      if (differences(shown[0], compare(view, buffer, camera, wet, "dry spell")) > 0) {
                          throw new AssertionError("The ground did not dry as it was");
                      }
                      // The scorch is in the layers from the start and shows once the front has passed.
                      var board = view.board();
                      var blast = new NuclearDetonation(new UUID(1, 2), board.scene().boardId(), AT, 0, 20, 4, 0, 0, List.of(),
                            NuclearDetonation.Kind.NUCLEAR);
                      board.combat().showVolumes = false;
                      board.combat().advance(0, true, List.of(new BoardScene.Detonation(blast)), false, board.damage());
                      draw(view, buffer, 3);
                      board.combat().advance(30, false, List.of(), false, board.damage());
                      compare(view, buffer, camera, shown[0], "blast's front");
                  }
                  return false;
              });
    }

    /** The 3D view and the Tactical View, which stays at the same zoom. */
    private static void compareViews(VulkanBoardSession view, VulkanBuffer buffer, BoardCamera camera, int[][] before, String what) {
        for (int i = 0; i < 2; i++) {
            camera.setTactical(i == 1, null);
            before[i] = compare(view, buffer, camera, before[i], what + (i == 1 ? " in the Tactical View" : ""));
            if (!view.board().cover().storing()) { throw new AssertionError("The ground was not stored after a " + what + ", view " + i); }
        }
        camera.setTactical(false, null);
    }

    /** Look at the board as it rests, then once more after a visit far away, which leaves nothing to read back. */
    private static int[] compare(VulkanBoardSession view, VulkanBuffer buffer, BoardCamera camera, int[] before, String what) {
        int[] now = draw(view, buffer, 1);
        if (differences(now, draw(view, buffer, 2)) > 0) { throw new AssertionError("The ground changed as it was read back"); }
        camera.center(BoardGeometry.center(AT, 0).add(6 * WIDTH * camera.camera.zoom, 0, 0));
        int[] far = draw(view, buffer, 2);
        if (differences(now, far) < now.length / 2) { throw new AssertionError("The view did not leave"); }
        camera.center(BoardGeometry.center(AT, 0));
        int stale = differences(now, draw(view, buffer, 3));
        if (stale > 0) { throw new AssertionError(stale + " pixels of the ground were kept from before a " + what); }
        if (before != null && differences(before, now) < 500) { throw new AssertionError("Missing " + what); }
        return now;
    }

    private static int[] draw(VulkanBoardSession view, VulkanBuffer buffer, int frames) {
        var pixels = buffer.mapped();
        for (int i = 0; i < frames; i++) {
            pixels = VulkanBoardPreview.render(view.board(), view.target(), view.commands(), buffer, 0);
        }
        var colors = new int[WIDTH * HEIGHT];
        pixels.asIntBuffer().get(colors);
        return colors;
    }

    private static int differences(int[] a, int[] b) {
        int count = 0;
        for (int i = 0; i < a.length; i++) { if (a[i] != b[i]) { count++; } }
        return count;
    }
}
