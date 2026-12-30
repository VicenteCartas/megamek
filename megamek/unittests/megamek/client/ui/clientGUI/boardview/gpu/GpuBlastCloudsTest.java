/* Copyright (C) 2026 The MegaMek Team. SPDX-License-Identifier: GPL-3.0-or-later */
package megamek.client.ui.clientGUI.boardview.gpu;

import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.zip.DeflaterOutputStream;
import javax.swing.SwingUtilities;

import megamek.client.ui.clientGUI.boardview.BoardMarker;
import megamek.common.Hex;
import megamek.common.NuclearDetonation;
import megamek.common.ResolvedAttack;
import megamek.common.SpecialHexDisplay;
import megamek.common.board.Board;
import megamek.common.board.Coords;
import megamek.common.planetaryConditions.Atmosphere;
import org.junit.jupiter.api.Test;
import org.megamek.render.math.BoundingBox;
import org.junit.jupiter.api.io.TempDir;

/** What a blast leaves in the air: where it stays, how it thins, and the colour of the ground its dust came from. */
class GpuBlastCloudsTest {
    private static final Coords LAND = new Coords(2, 2), WATER = new Coords(5, 4);

    @TempDir Path folder;

    /** Three recordings of the same empty layer, two moments each. */
    private GpuBlastClouds clouds() throws Exception {
        var packed = new ByteArrayOutputStream();
        try (var out = new DeflaterOutputStream(packed)) { out.write(new byte[GpuBlastClouds.SIDE * GpuBlastClouds.SIDE / 2]); }
        var data = ByteBuffer.allocate(16 + 3 * (24 + 32) + 4 + packed.size() + 6 * 2048).order(ByteOrder.LITTLE_ENDIAN);
        data.putInt(0x424c5354).putInt(6).putInt(1).putInt(3);
        for (int run = 0; run < 3; run++) { for (int value : new int[] { 2 * run, 0, 1, 64, 15, 64 }) { data.putInt(value); } }
        for (int run = 0; run < 3; run++) { for (float value : new float[] { 0, 10, 10, 1, 1, 10, 10, 1 }) { data.putFloat(value); } }
        data.putInt(packed.size()).put(packed.toByteArray());
        return new GpuBlastClouds(Files.write(folder.resolve("blast.bin"), data.array()));
    }

    private static BoardAtmosphere.Settings air(Atmosphere pressure) {
        return new BoardAtmosphere.Settings(13, 0, 0, 2, 0, 0, new BoardAtmosphere.Effects(0, 0, 0, 0, 0, 0, 0), pressure);
    }

    private static BoardScene struck(Coords at) throws Exception { return struck(at, 20); }

    private static BoardScene struck(Coords at, int reach) throws Exception {
        Hex[] hexes = new Hex[42];
        Arrays.setAll(hexes, index -> new Hex(0));
        // A lake and a paved place three hexes wide around the two that are looked at.
        for (int x = 0; x < 7; x++) {
            for (int y = 0; y < 6; y++) {
                if (new Coords(x, y).distance(WATER) <= 1) { hexes[x + y * 7] = new Hex(0, "water:2", ""); }
                if (new Coords(x, y).distance(new Coords(0, 0)) <= 1) { hexes[x + y * 7] = new Hex(0, "pavement:1", ""); }
            }
        }
        Board board = new Board();
        board.newData(7, 6, hexes, null);
        try (GpuBoardFixture fixture = GpuBoardFixture.create(board)) {
            board.addSpecialHexDisplay(at, SpecialHexDisplay.blast(fixture.view.getGame().getRoundCount(), reach));
            SwingUtilities.invokeAndWait(fixture.source::refresh);
            return fixture.source.takeFrame().scene();
        }
    }

    private static boolean asked(BoardScene.Animation event) {
        var scene = UnitPlaybackFixture.scene();
        var playback = new UnitPlayback();
        playback.accept(List.of(event), scene, ignored -> false);
        boolean waiting = playback.strikeAhead();
        playback.advance(0, UnitMotion.Speed.NORMAL);
        assertEquals(waiting, playback.strikeAhead(), "As it waits, so while it plays");
        playback.finish();
        assertFalse(playback.strikeAhead(), "Over and gone");
        return waiting;
    }

    private static BoardScene.Combat round(String munition) {
        var gunner = UnitPlaybackFixture.unit(1, 0);
        var target = UnitPlaybackFixture.unit(2, 1);
        var plain = UnitPlaybackFixture.attack(gunner, target, ResolvedAttack.Kind.SHOT, true);
        var result = plain.result();
        var shot = new ResolvedAttack.Shot("", Set.of(munition), true, false, 1, 0, true).withDamagePerHit(20);
        return new BoardScene.Combat(new ResolvedAttack(result.id(), result.kind(), result.attacker(), result.target(), result.targetType(),
              result.equipmentIndex(), "ISLongTom", result.limb(), true, null, shot), gunner, target, plain.destination());
    }

    /** The clouds cost memory and time (VulkanCombat#loadClouds): shells and explosions, which have none of these, must not ask for them. */
    @Test
    void onlyAStrikeAsksForTheClouds() {
        var at = new Coords(0, 0);
        assertFalse(asked(round("M_STANDARD")));
        assertFalse(asked(round("M_CLUSTER")));
        assertFalse(asked(new BoardScene.Detonation(NuclearDetonation.explosion(UUID.randomUUID(), 0, at, 0, 80, 8))));
        assertTrue(asked(round("M_DAVY_CROCKETT_M")));
        assertTrue(asked(new BoardScene.Detonation(NuclearDetonation.orbitalBombardment(UUID.randomUUID(), 0, at, 0, 100, 4))));
        assertTrue(asked(new BoardScene.Detonation(new NuclearDetonation(UUID.randomUUID(), 0, at, 0, 100, 5, 40, 0))));
        var shell = new BoardMarker(BoardMarker.Kind.ARTILLERY_INCOMING, LAND, 0);
        assertFalse(GpuBlastClouds.marked(List.of(shell)));
        assertTrue(GpuBlastClouds.marked(List.of(shell, new BoardMarker(BoardMarker.Kind.NUKE_INCOMING, LAND, 0))));
        assertTrue(GpuBlastClouds.marked(List.of(new BoardMarker(BoardMarker.Kind.ORBITAL_INCOMING, LAND, 0))));
        assertTrue(GpuBlastClouds.marked(List.of(new BoardMarker(BoardMarker.Kind.BLAST_DUST, LAND, 0))), "A loaded game, or a player who comes back");
    }

    private boolean dusty(BoardScene scene, Atmosphere pressure) throws Exception {
        var clouds = clouds();
        for (int i = 0; i < 40; i++) { clouds.settle(scene, air(pressure), i * .1f, hex -> 1); }
        return clouds.dusty();
    }

    @Test
    void dustStaysInAirOverLandAlone() throws Exception {
        BoardScene land = struck(LAND);
        assertTrue(dusty(land, Atmosphere.STANDARD));
        assertTrue(dusty(land, Atmosphere.THIN));
        assertFalse(dusty(struck(LAND, 3), Atmosphere.TRACE));
        assertFalse(dusty(struck(LAND, 3), Atmosphere.VACUUM));
        assertFalse(dusty(struck(WATER), Atmosphere.STANDARD));
    }

    @Test
    void withoutAirTheThrownEarthLiesWhereItFell() throws Exception {
        BoardScene scene = struck(LAND);
        for (var pressure : new Atmosphere[] { Atmosphere.STANDARD, Atmosphere.VACUUM }) {
            var clouds = clouds();
            for (int i = 0; i < 40; i++) { clouds.settle(scene, air(pressure), i * .1f, hex -> 1); }
            clouds.soils(scene);
            var out = new float[GpuBlastClouds.HEADER + GpuBlastClouds.MOST * GpuBlastClouds.FLOATS];
            assertEquals(1, clouds.pack(List.of(), List.of(), true, BoardAtmosphere.lighting(air(pressure)), air(pressure), 1, 1, out, new BoundingBox()));
            assertEquals(pressure == Atmosphere.STANDARD ? 2 : 0, out[GpuBlastClouds.HEADER + 11], "a layer of dust, or a recording");
            if (pressure == Atmosphere.VACUUM) { assertEquals(clouds.length(GpuBlastClouds.Flow.CURTAIN), out[GpuBlastClouds.HEADER + 43], "at its last moment"); }
        }
    }

    @Test
    void theBlastsOwnCloudHidesTheDustUntilItGoes() throws Exception {
        BoardScene scene = struck(LAND);
        var clouds = clouds();
        for (int i = 0; i < 40; i++) { clouds.settle(scene, air(Atmosphere.STANDARD), i * .1f, hex -> LAND.equals(hex) ? 0 : 1); }
        assertFalse(clouds.dusty());
        for (int i = 40; i < 50; i++) { clouds.settle(scene, air(Atmosphere.STANDARD), i * .1f, hex -> 1); }
        assertTrue(clouds.dusty());
    }

    /** The changed ground shows with the blast's first frame, so that frame must already be white, corners included. */
    @Test
    void theFlashHidesTheChangedGroundFromItsFirstFrame() {
        for (int type : new int[] { 1, 3 }) {
            var blasts = new GpuArtilleryBlast();
            blasts.detonate(org.megamek.render.math.Vector3.Zero, new megamek.common.ResolvedAttack.Shot("", java.util.Set.of(), true, false, 1, 0, true).withNuclearType(type), null, 1);
            for (int frame = 0; frame < 9; frame++) {
                // atmosphere-grade.glsl's flashGlare: a corner gets .4 of it.
                assertTrue(.4f * blasts.flash().intensity() > .75f, "type " + type + ", frame " + frame + ": " + blasts.flash().intensity());
                blasts.advance(1 / 60f);
            }
        }
    }

    @Test
    void theVeilThinsRoundByRoundAndNeverHidesTheBoard() {
        for (int reach : new int[] { 1, 3, 20, 200 }) {
            float last = .61f;
            for (int age = 0; age <= megamek.client.ui.clientGUI.boardview.BoardMarker.dustRounds(reach); age++) {
                float veil = GpuBlastClouds.veil(reach, age, air(Atmosphere.STANDARD));
                assertTrue(veil < last, reach + " hexes after " + age + " rounds: " + veil);
                last = veil;
            }
            assertEquals(0, last);
        }
    }

    private static int red(ByteBuffer soils, Coords at, int half) {
        var centre = BoardGeometry.center(at, 0);
        int side = GpuBlastClouds.SOILS;
        int x = (int) (centre.x / BoardGeometry.centerX(new Coords(7, 0)) * side), y = (int) ((1 - centre.y / BoardGeometry.centerY(new Coords(0, 6))) * side);
        return soils.get(((half * side + y) * side + x) * 4) & 255;
    }

    @Test
    void dustHasTheColourOfTheGroundUnderIt() throws Exception {
        BoardScene scene = struck(LAND);
        var clouds = clouds();
        ByteBuffer soils = clouds.soils(scene);
        for (var expected : java.util.Map.of(new Coords(0, 0), GpuBlastClouds.MASONRY, WATER, GpuBlastClouds.SPRAY).entrySet()) {
            // Colours run into one another over 40 m, over 150 m in the second half: that is dust which has travelled.
            float own = 255 * expected.getValue().r, plain = 255 * GpuBlastClouds.soil(scene.tile(new Coords(3, 1))).r;
            float near = Math.abs(red(soils, expected.getKey(), 0) - own), far = Math.abs(red(soils, expected.getKey(), 1) - own);
            assertTrue(near < .2f * Math.abs(plain - own), expected + " is " + near + " off, plain ground " + Math.abs(plain - own));
            assertTrue(near < far, expected + " is " + near + " off, and " + far + " where the dust has travelled");
        }
        assertNull(clouds.soils(scene), "Nothing goes to the card while the ground is as it was");
    }
}
