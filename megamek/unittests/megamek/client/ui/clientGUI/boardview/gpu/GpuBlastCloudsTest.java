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
import megamek.client.ui.clientGUI.boardview.gpu.GpuBlastClouds.Recordings;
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

    /** Eleven recordings of the same empty layer, two moments each. */
    private GpuBlastClouds clouds() throws Exception {
        var packed = new ByteArrayOutputStream();
        try (var out = new DeflaterOutputStream(packed)) { out.write(new byte[GpuBlastClouds.SIDE * GpuBlastClouds.SIDE / 2]); }
        var data = ByteBuffer.allocate(16 + 11 * (24 + 32) + 4 + packed.size() + 22 * 2048).order(ByteOrder.LITTLE_ENDIAN);
        data.putInt(0x424c5354).putInt(22).putInt(1).putInt(11);
        for (int run = 0; run < 11; run++) { for (int value : new int[] { 2 * run, 0, 1, 64, 15, 64 }) { data.putInt(value); } }
        for (int run = 0; run < 11; run++) { for (float value : new float[] { 0, 10, 10, 1, 1, 10, 10, 1 }) { data.putFloat(value); } }
        data.putInt(packed.size()).put(packed.toByteArray());
        return new GpuBlastClouds(Files.write(folder.resolve("blast.bin"), data.array()), Recordings.ALL);
    }

    static BoardAtmosphere.Settings air(Atmosphere pressure) {
        return new BoardAtmosphere.Settings(13, 0, 0, 2, 0, 0, new BoardAtmosphere.Effects(0, 0, 0, 0, 0, 0, 0), pressure);
    }

    private static BoardScene struck(Coords at) throws Exception { return struck(at, 20); }

    private static BoardScene struck(Coords at, int reach) throws Exception { return struck(at, reach, "pavement:1"); }

    private static BoardScene struck(Coords at, int reach, String corner) throws Exception {
        Hex[] hexes = new Hex[42];
        Arrays.setAll(hexes, index -> new Hex(0));
        // A lake and a paved place three hexes wide around the two that are looked at.
        for (int x = 0; x < 7; x++) {
            for (int y = 0; y < 6; y++) {
                if (new Coords(x, y).distance(WATER) <= 1) { hexes[x + y * 7] = new Hex(0, "water:2", ""); }
                if (new Coords(x, y).distance(new Coords(0, 0)) <= 1) { hexes[x + y * 7] = new Hex(0, corner, ""); }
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

    private static Recordings asked(BoardScene.Animation event) {
        var scene = UnitPlaybackFixture.scene();
        var playback = new UnitPlayback();
        playback.accept(List.of(event), scene, ignored -> false);
        var waiting = playback.recordings();
        playback.advance(0, UnitMotion.Speed.NORMAL);
        assertEquals(waiting, playback.recordings(), "As it waits, so while it plays");
        playback.finish();
        assertEquals(Recordings.NONE, playback.recordings(), "Over and gone");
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

    /** The clouds cost memory and time (VulkanCombat#loadClouds): any fire can destroy a unit and asks for the small ones, strikes for all. */
    @Test
    void everyBlastAsksForTheRecordingsItNeeds() {
        megamek.common.equipment.EquipmentType.initializeTypes();
        var at = new Coords(0, 0);
        assertEquals(Recordings.SHELLS, asked(UnitPlaybackFixture.attack(UnitPlaybackFixture.unit(1, 0), UnitPlaybackFixture.unit(2, 1), ResolvedAttack.Kind.SHOT, true)));
        assertEquals(Recordings.NONE, asked(new BoardScene.SceneUpdate(UnitPlaybackFixture.scene())));
        for (String munition : List.of("M_STANDARD", "M_CLUSTER", "M_FASCAM")) { assertEquals(Recordings.SHELLS, asked(round(munition)), munition); }
        for (String munition : List.of("M_FAE", "M_INFERNO_IV", "M_DAVY_CROCKETT_M")) { assertEquals(Recordings.ALL, asked(round(munition)), munition); }
        assertEquals(Recordings.ALL, asked(new BoardScene.Detonation(NuclearDetonation.explosion(UUID.randomUUID(), 0, at, 0, 80, 8))));
        assertEquals(Recordings.ALL, asked(new BoardScene.Detonation(NuclearDetonation.orbitalBombardment(UUID.randomUUID(), 0, at, 0, 100, 4))));
        var shells = new BoardMarker(BoardMarker.Kind.ARTILLERY_INCOMING, LAND, 0);
        assertEquals(Recordings.NONE, GpuBlastClouds.recordings(List.of(new BoardMarker(BoardMarker.Kind.MINEFIELD, LAND, 0))));
        assertEquals(Recordings.SHELLS, GpuBlastClouds.recordings(List.of(shells, new BoardMarker(BoardMarker.Kind.BLAST_DUST, LAND, 0))));
        assertEquals(Recordings.ALL, GpuBlastClouds.recordings(List.of(shells, new BoardMarker(BoardMarker.Kind.NUKE_INCOMING, LAND, 0))));
        assertEquals(Recordings.ALL, GpuBlastClouds.recordings(List.of(new BoardMarker(BoardMarker.Kind.ORBITAL_INCOMING, LAND, 0))));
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
            clouds.soils(scene, 1);
            var out = new float[GpuBlastClouds.LIST + 4 * GpuBlastClouds.BOMBLETS];
            assertEquals(1, clouds.pack(List.of(), List.of(), true, BoardAtmosphere.lighting(air(pressure)), air(pressure), 1, out, new BoundingBox()));
            assertEquals(pressure == Atmosphere.STANDARD ? 5 : GpuBlastClouds.Flow.CURTAIN.kind, out[GpuBlastClouds.HEADER + 11], "a layer of dust, or a recording");
            if (pressure == Atmosphere.VACUUM) { assertEquals(clouds.length(GpuBlastClouds.Flow.CURTAIN), out[GpuBlastClouds.HEADER + 40], "at its last moment"); }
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
        ByteBuffer soils = clouds.soils(scene, 1);
        for (var expected : java.util.Map.of(new Coords(0, 0), GpuBlastClouds.MASONRY, WATER, GpuBlastClouds.SPRAY).entrySet()) {
            // Colours run into one another over 40 m, over 150 m in the second half: that is dust which has travelled.
            float own = 255 * expected.getValue().r, plain = 255 * GpuBlastClouds.soil(scene.tile(new Coords(3, 1))).r;
            float near = Math.abs(red(soils, expected.getKey(), 0) - own), far = Math.abs(red(soils, expected.getKey(), 1) - own);
            assertTrue(near < .2f * Math.abs(plain - own), expected + " is " + near + " off, plain ground " + Math.abs(plain - own));
            assertTrue(near < far, expected + " is " + near + " off, and " + far + " where the dust has travelled");
        }
        assertNull(clouds.soils(scene, 2), "Nothing goes to the card while the ground is as it was");
    }

    /** Dust over a town that falls must not turn from grey to brown within one frame. Stone and spray differ more here. */
    @Test
    void dustTakesOnChangedGroundGradually() throws Exception {
        BoardScene town = struck(LAND), ruins = struck(LAND, 20, "water:2");
        var there = new Coords(0, 0);
        int after = red(clouds().soils(ruins, 0), there, 0);
        var clouds = clouds();
        int before = red(clouds.soils(town, 10), there, 0), last = before;
        assertTrue(Math.abs(after - before) > 10, before + " to " + after);
        for (float seconds = 10.02f; seconds < 16; seconds += .02f) {
            var soils = clouds.soils(ruins, seconds);
            if (soils == null) { continue; }
            int now = red(soils, there, 0);
            assertTrue(Math.abs(now - last) <= 2, "from " + last + " to " + now + " at " + seconds);
            last = now;
        }
        assertEquals(after, last, 1);
        // Where no dust has been drawn for a while there is nothing to turn.
        assertEquals(before, red(clouds.soils(town, 60), there, 0), 1);
    }

    /** A shell lifts one burst and a cluster round one carpet, which knows where and when each bomblet comes down. */
    @Test
    void artilleryLiftsItsOwnClouds() throws Exception {
        megamek.common.equipment.EquipmentType.initializeTypes();
        BoardScene scene = struck(LAND);
        for (var pressure : new Atmosphere[] { Atmosphere.STANDARD, Atmosphere.VACUUM }) {
            var blasts = new GpuArtilleryBlast();
            for (String munition : new String[] { "M_STANDARD", "M_CLUSTER" }) {
                var profile = GpuArtilleryBlastTest.shot(true, munition).withDamagePerHit(20);
                blasts.detonate(BoardGeometry.center(LAND, 0), profile, GroundDamagePlaybackTest.shot("ISLongTom", true, profile), munition.hashCode());
            }
            assertFalse(blasts.clouds(scene, air(pressure)).isEmpty(), "The first frame brings the mark on the ground, so the burst already stands over it");
            blasts.advance(1);
            var live = blasts.clouds(scene, air(pressure));
            assertEquals(List.of(pressure == Atmosphere.VACUUM ? GpuBlastClouds.Flow.CURTAIN : GpuBlastClouds.Flow.SHELL, GpuBlastClouds.Flow.CARPET),
                  live.stream().map(GpuBlastClouds.Cloud::flow).toList());
            assertEquals(4 * 55, live.getLast().bomblets().length);
            var clouds = clouds();
            clouds.soils(scene, 1);
            var out = new float[GpuBlastClouds.LIST + 4 * GpuBlastClouds.BOMBLETS];
            assertEquals(2, clouds.pack(live, List.of(), false, BoardAtmosphere.lighting(air(pressure)), air(pressure), 1, out, new BoundingBox()));
            assertEquals(55, clouds.bomblets());
            assertEquals(live.getLast().bomblets()[3], out[GpuBlastClouds.LIST + 3], "the moment the first one lands");
        }
    }

    /** Every frame of a death reports it, and it burns once: a fireball whose smoke goes on after the attack; without air there is none. */
    @Test
    void aUnitBlowsUpOnce() throws Exception {
        BoardScene scene = struck(LAND);
        for (var pressure : new Atmosphere[] { Atmosphere.STANDARD, Atmosphere.VACUUM }) {
            var blasts = new GpuArtilleryBlast();
            var hull = BoardGeometry.center(LAND, 1);
            for (int frame = 0; frame < 30; frame++) {
                blasts.wreck(LAND, hull, BoardRelief.metres(9), false, 1);
                blasts.wreck(WATER, hull, BoardRelief.metres(2), true, 2);
                blasts.advance(1 / 30f);
            }
            var live = blasts.clouds(scene, air(pressure));
            assertEquals(List.of(GpuBlastClouds.Flow.WRECK, GpuBlastClouds.Flow.WRECK), live.stream().map(GpuBlastClouds.Cloud::flow).toList());
            assertTrue(live.getFirst().scale() > 4 * live.getLast().scale() && live.getFirst().seconds() < live.getLast().seconds(), "The smaller one burns faster");
            assertEquals(pressure == Atmosphere.STANDARD, live.getFirst().opacity() > .5f);
            var lights = new java.util.ArrayList<GpuLavaLighting.Source>();
            blasts.lights(lights);
            assertFalse(lights.isEmpty());
            blasts.advance(4);
            assertEquals(1, blasts.size(), "The unit's smoke outlasts that of the ammunition");
            blasts.advance(5);
            assertEquals(0, blasts.size());
        }
    }

    /** A strike can kill more units at once than there are clouds to draw. Each still burns from its own moment on, not anew on every frame. */
    @Test
    void manyUnitsBlowUpTogether() throws Exception {
        var blasts = new GpuArtilleryBlast();
        var units = java.util.stream.Stream.generate(Object::new).limit(3 * GpuArtilleryBlast.MAX_BLASTS).toList();
        for (int frame = 0; frame < 30; frame++) {
            units.forEach(unit -> blasts.wreck(unit, BoardGeometry.center(LAND, 1), BoardRelief.metres(9), false, 1));
            blasts.advance(1 / 30f);
        }
        assertTrue(blasts.clouds(struck(LAND), air(Atmosphere.STANDARD)).stream().allMatch(cloud -> cloud.seconds() > .9f));
    }

    /** Fuel burns as one cloud: a fuel-air round's begins as a cold mist, an exploding tank's stirs a ring of dust too; without air neither burns. */
    @Test
    void fuelBurnsInAirAlone() throws Exception {
        megamek.common.equipment.EquipmentType.initializeTypes();
        BoardScene scene = struck(LAND);
        for (var pressure : new Atmosphere[] { Atmosphere.STANDARD, Atmosphere.VACUUM }) {
            var blasts = new GpuArtilleryBlast();
            var profile = GpuArtilleryBlastTest.shot(true, "M_FAE").withDamagePerHit(20);
            blasts.detonate(BoardGeometry.center(LAND, 0), profile, GroundDamagePlaybackTest.shot("ISLongTom", true, profile), 1);
            blasts.advance(.2f);
            if (pressure == Atmosphere.STANDARD) {
                var mist = blasts.clouds(scene, air(pressure));
                assertEquals(List.of(GpuBlastClouds.Flow.FUEL), mist.stream().map(GpuBlastClouds.Cloud::flow).toList());
                assertEquals(0, mist.getFirst().hot());
                blasts.advance(1);
                assertTrue(blasts.clouds(scene, air(pressure)).getFirst().hot() > .5f);
            }
            blasts.clear();
            var tank = new megamek.common.weapons.handlers.NukeStats();
            tank.baseDamage = 100;
            tank.degradation = 10;
            blasts.detonateNuclear(BoardGeometry.center(LAND, 0), tank, 2, megamek.common.NuclearDetonation.Kind.EXPLOSION);
            blasts.advance(.5f);
            assertEquals(pressure == Atmosphere.VACUUM ? List.of(GpuBlastClouds.Flow.CURTAIN) : List.of(GpuBlastClouds.Flow.FRONT, GpuBlastClouds.Flow.FUEL),
                  blasts.clouds(scene, air(pressure)).stream().map(GpuBlastClouds.Cloud::flow).sorted().toList());
        }
    }
}
