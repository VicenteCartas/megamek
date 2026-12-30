/* Copyright (C) 2026 The MegaMek Team. SPDX-License-Identifier: GPL-3.0-or-later */
package megamek.client.ui.clientGUI.boardview.gpu;

import static org.junit.jupiter.api.Assertions.*;
import static org.megamek.render.InstancePass.INSTANCE_FLOATS;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import megamek.common.ResolvedAttack;
import megamek.common.board.Coords;
import megamek.common.board.HexStructure;
import megamek.common.board.SurfaceDemo;
import megamek.common.units.Targetable;
import megamek.common.units.UnitLocation;
import org.junit.jupiter.api.Test;
import org.megamek.render.math.Matrix4;
import org.megamek.render.math.Vector3;
import org.megamek.render.vulkan.VulkanIndexedBatch;

/** Where the pieces of a walkable surface and of the building beneath it come down ({@link SurfaceDemo}). */
class VulkanFallsTest {
    private static final Coords ANCHOR = new Coords(8, 8);
    private static final Coords NORTH = SurfaceDemo.deck(ANCHOR).get(1), EAST = SurfaceDemo.deck(ANCHOR).get(3);
    /** Long enough for every piece to lie still. */
    private static final double SETTLED = 5;
    /** The wreck beneath a piece and half its own size, in levels. */
    private static final float PILE = 1.6f;

    private final BoardScene scene;
    private final Map<Coords, BoardBridge.Shape> decks = new HashMap<>();
    private final VulkanFallClock clock = new VulkanFallClock();
    private final VulkanFalls falls = new VulkanFalls();
    private final List<VulkanModel> models = new ArrayList<>();
    private final Set<HexStructure> fallen = new HashSet<>();
    private float[] records = {};

    /** A piece's middle as it is drawn, in levels over the ground, and the hex and the structure it belongs to. */
    private record Piece(Coords owner, Coords over, float x, float y, float level) { }

    VulkanFallsTest() throws Exception {
        scene = BoardScenes.scene(SurfaceDemo.board(18, 18, 0, ANCHOR));
        falls.capture(scene, Set.of(deck(ANCHOR), base(ANCHOR), deck(NORTH), deck(EAST)));
        var prepared = GpuAuthoredBuilding.prepare(scene, scene.tiles());
        for (var tile : scene.tiles()) {
            for (var feature : tile.features()) {
                if (!GpuAuthoredBuilding.supports(feature)) { continue; }
                var share = prepared.get(GpuAuthoredBuilding.layout(scene, tile, feature));
                if (share == null) { continue; }
                if (share.shape() != null) { decks.put(tile.coords(), share.shape()); }
                float scale = BoardGeometry.hexScale();
                falls.structure(tile.coords(), feature, VulkanModel.Parts.baked((RigidGlb.Data) share.levels().getFirst()).solid(),
                      new Matrix4().setToTranslation(BoardGeometry.centerX(tile.coords()), BoardGeometry.centerY(tile.coords()), 0)
                            .scale(scale, scale, scale), 0, 0xffffff, new BitSet());
            }
        }
        falls.prepare(null, decks, null, (model, run) -> {
            for (int i = 0; i < run.size; i += INSTANCE_FLOATS) { models.add(model); }
        });
        falls.first(0);
        falls.track(clock, 1);
    }

    private HexStructure deck(Coords at) { return new HexStructure(at, scene.boardId(), true); }
    private HexStructure base(Coords at) { return new HexStructure(at, scene.boardId(), false); }

    /** One shot brings the structures down. */
    private void hit(HexStructure... structures) {
        var target = new UnitLocation(-1, ANCHOR, 0, 0, scene.boardId());
        var result = new ResolvedAttack(new UUID(1, 2), ResolvedAttack.Kind.SHOT, target, target, Targetable.TYPE_BUILDING, 0,
              "ISAC20", 0, true);
        fallen.addAll(List.of(structures));
        clock.hit(new BoardScene.Combat(result, null, null, new BoardScene.Waypoint(ANCHOR, 0, 0), false, false, false, null,
              List.of(structures).stream().map(structure -> BoardScene.TileTransition.collapse(scene,
                    scene.tile(structure.coords()), structure.deck(), null)).toList()));
    }

    /** What is drawn of the pieces {@code seconds} later. */
    private List<Piece> pieces(double seconds) {
        var batch = mock(VulkanIndexedBatch.class);
        doAnswer(call -> records = call.getArgument(2, float[].class).clone()).when(batch)
              .updateInstances(any(), anyInt(), any(float[].class));
        clock.advance(seconds, null, 0);
        falls.apply(null, batch, null);
        var result = new ArrayList<Piece>();
        for (int i = 0, at = 0; at < records.length; i++, at += INSTANCE_FLOATS) {
            if (records[at + 13] == 0) { continue; }
            var pose = new Matrix4();
            int[] lanes = { Matrix4.M03, 0, Matrix4.M13, 1, Matrix4.M23, 2, Matrix4.M00, 3, Matrix4.M10, 4, Matrix4.M20, 5,
                  Matrix4.M01, 6, Matrix4.M11, 8, Matrix4.M21, 9, Matrix4.M02, 10, Matrix4.M12, 11, Matrix4.M22, 14 };
            for (int lane = 0; lane < lanes.length; lane += 2) { pose.val[lanes[lane]] = records[at + lanes[lane + 1]]; }
            var middle = models.get(i).box().getCenter(new Vector3()).mul(pose);
            result.add(new Piece(scene.tiles().get((int) records[at + 13] - 1).coords(),
                  BoardGeometry.tile(scene, middle.x, middle.y).coords(), middle.x, middle.y, middle.z / BoardGeometry.level()));
        }
        return result;
    }

    /** Every piece lies on something that still stands, or on the ground. */
    private void assertNoneHangs(List<Piece> pieces) {
        for (var piece : pieces) {
            var tile = scene.tile(piece.over());
            var tops = new ArrayList<>(List.of(0f));
            if (tile.building() && !fallen.contains(base(piece.over()))) { tops.add((float) tile.cover().height()); }
            if (decks.containsKey(piece.over()) && !fallen.contains(deck(piece.over()))) {
                tops.add(BoardBridge.drawnTop(decks.get(piece.over()), tile, piece.x(), piece.y()) / BoardGeometry.level());
            }
            assertTrue(tops.stream().anyMatch(top -> lies(piece, top)), piece + " hangs over " + tops);
        }
    }

    private static boolean lies(Piece piece, float top) { return piece.level() > top - .2f && piece.level() < top + PILE; }

    private static Set<Coords> owners(List<Piece> pieces) { return pieces.stream().map(Piece::owner).collect(Collectors.toSet()); }

    @Test void aFallenSurfaceLiesOnTheRoofUntilTheBuildingFallsToo() {
        assertTrue(pieces(1).isEmpty(), "Nothing moves before the hit");
        float roof = scene.tile(ANCHOR).cover().height();
        hit(deck(ANCHOR));
        int all = pieces(0).size();
        assertTrue(all > 1);
        assertTrue(pieces(.3).stream().anyMatch(piece -> piece.level() > roof + PILE), "On its way");
        var lying = pieces(SETTLED);
        assertEquals(all, lying.size());
        assertNoneHangs(lying);
        var onRoof = lying.stream().filter(piece -> piece.over().equals(ANCHOR)).toList();
        assertFalse(onRoof.isEmpty());
        onRoof.forEach(piece -> assertTrue(lies(piece, roof), piece + " is not on the roof"));

        hit(base(ANCHOR));
        assertTrue(pieces(0).size() > all, "The building's own pieces are beside them");
        var down = pieces(SETTLED);
        assertNoneHangs(down);
        assertEquals(Set.of(ANCHOR), owners(down));
    }

    @Test void aFallenBuildingLeavesTheSurfaceOverIt() {
        hit(base(ANCHOR));
        float surface = SurfaceDemo.deckHeights(ANCHOR).get(ANCHOR);
        for (double seconds : new double[] { 0, .3, SETTLED }) {
            var pieces = pieces(seconds);
            assertFalse(pieces.isEmpty());
            pieces.forEach(piece -> assertTrue(piece.level() < surface - 1, piece + " is a piece of the surface"));
        }
        assertNoneHangs(pieces(0));
    }

    @Test void bothFallToTheGround() {
        hit(base(ANCHOR), deck(ANCHOR));
        var pieces = pieces(SETTLED);
        assertNoneHangs(pieces);
        assertTrue(pieces.stream().allMatch(piece -> lies(piece, 0)));
    }

    /** The boom leans from its foot in the north over the east hex. */
    @Test void aMastFallsOnTheSurfaceBesideItAndDownWithThat() {
        hit(deck(NORTH));
        var lying = pieces(SETTLED);
        assertNoneHangs(lying);
        float surface = SurfaceDemo.deckHeights(ANCHOR).get(EAST);
        assertTrue(lying.stream().anyMatch(piece -> piece.over().equals(EAST) && lies(piece, surface)), lying.toString());
        hit(deck(EAST));
        var down = pieces(SETTLED);
        assertNoneHangs(down);
        assertEquals(Set.of(NORTH, EAST), owners(down));
    }
}
