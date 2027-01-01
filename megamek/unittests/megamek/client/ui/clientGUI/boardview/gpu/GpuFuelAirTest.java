/* Copyright (C) 2026 The MegaMek Team. SPDX-License-Identifier: GPL-3.0-or-later */
package megamek.client.ui.clientGUI.boardview.gpu;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import megamek.common.ResolvedAttack;
import megamek.common.board.Coords;
import megamek.common.equipment.EquipmentType;
import megamek.common.planetaryConditions.Atmosphere;
import megamek.common.units.Entity;
import megamek.common.units.Targetable;
import megamek.common.units.UnitLocation;
import megamek.common.weapons.handlers.AreaEffectHelper;
import megamek.common.weapons.handlers.AreaEffectHelper.FuelAirStrength;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.megamek.render.math.Vector2;
import org.megamek.render.math.Vector3;

/**
 * A fuel-air (FAE) round: it lights every hex in its radius a moment after landing, burns one patch rather than digging
 * a crater, shows its terrain changes at that ignition, and follows the rules in thin air and vacuum.
 */
class GpuFuelAirTest {
    @BeforeAll
    static void loadEquipment() {
        EquipmentType.initializeTypes();
    }

    @Test
    void fuelAirBurnsAsTheAtmosphereAllows() {
        assertEquals(FuelAirStrength.FULL, AreaEffectHelper.fuelAirStrength(Atmosphere.STANDARD, false));
        assertEquals(FuelAirStrength.HALF, AreaEffectHelper.fuelAirStrength(Atmosphere.THIN, false));
        assertEquals(FuelAirStrength.NONE, AreaEffectHelper.fuelAirStrength(Atmosphere.TRACE, false));
        assertEquals(FuelAirStrength.NONE, AreaEffectHelper.fuelAirStrength(Atmosphere.VACUUM, false));
        assertEquals(FuelAirStrength.NONE, AreaEffectHelper.fuelAirStrength(Atmosphere.STANDARD, true), "Space");
    }

    @Test
    void fuelAirDamageFollowsItsOwnTableNotTheUsualFalloff() {
        assertEquals(List.of(20, 10, 5, 0), List.of(AreaEffectHelper.fuelAirRingDamage(2, 0),
              AreaEffectHelper.fuelAirRingDamage(2, 1), AreaEffectHelper.fuelAirRingDamage(2, 2),
              AreaEffectHelper.fuelAirRingDamage(2, 3)), "An Arrow IV's");
        assertEquals(10, AreaEffectHelper.fuelAirRingDamage(1, 0), "A Thumper's");
    }

    /** An Arrow IV's fuel-air round covers its R2: 19 hexes, burnt one after another under the first flames. */
    @Test
    void itBurnsEveryHexInItsRadiusUnderItsFlamesAndDigsNoCrater() {
        assertTrue(GpuArtilleryBlast.leavesNoCrater("ISArrowIV", fuelAir()));
        List<GpuGroundDamage.Impact> beforeFire = marks(FuelAirStrength.FULL,
              GpuArtilleryBlast.FUEL_AIR_CHAR_SECONDS - .05f);
        assertEquals(0, beforeFire.size(), "Nothing is burnt before the flames hide the ground");
        assertEquals(1, marks(FuelAirStrength.FULL, GpuArtilleryBlast.FUEL_AIR_CHAR_SECONDS + .5f * GpuArtilleryBlast.FUEL_AIR_CHAR_STEP).size());
        List<GpuGroundDamage.Impact> charred = marks(FuelAirStrength.FULL, GpuArtilleryBlast.FUEL_AIR_CHAR_SECONDS + 19 * GpuArtilleryBlast.FUEL_AIR_CHAR_STEP);
        assertEquals(19, charred.size(), "The target hex and both rings");
        for (GpuGroundDamage.Impact mark : charred) {
            assertEquals(GpuGroundDamage.Style.BURN, mark.style(), "It burns rather than digs");
        }
    }

    /** The marks of its hexes are parts of one burnt patch, which no hex's outline cuts off. */
    @Test
    void itsHexesBurnToOnePatchDeepInTheMiddleAndThinTowardsAnUnevenRim() {
        var damage = burnt(FuelAirStrength.FULL);
        int[] texels = directory(damage);
        int columns = damage.tileColumns(), deepest = 0;
        double[] depth = new double[4];
        int[] count = new int[4];
        var rim = new ArrayList<Float>();
        var patch = new BitSet();
        for (int i = 0; i < texels.length; i++) {
            float x = (i % columns + .5f) * damage.tileWorldSize(), y = -(i / columns + .5f) * damage.tileWorldSize();
            int ring = Math.min(3, TARGET.distance(hexAt(x, y)));
            assertEquals(0, texels[i] & ~CHAR, "It leaves no layer, no nuclear and no authored scorch");
            int charred = texels[i] >>> 20;
            depth[ring] += charred;
            count[ring]++;
            deepest = Math.max(deepest, charred);
            if (charred == 0) { continue; }
            patch.set(i);
            if (texels[i - 1] == 0 || texels[i + 1] == 0 || texels[i - columns] == 0 || texels[i + columns] == 0) {
                rim.add(Vector2.len(x - BoardGeometry.centerX(TARGET), y - BoardGeometry.centerY(TARGET)) / BoardGeometry.height());
            }
        }
        for (int ring = 0; ring < 4; ring++) { depth[ring] /= count[ring]; }
        assertEquals(15, deepest, "The middle is charred as deep as the directory can tell");
        assertTrue(depth[0] > 1.2 * depth[1] && depth[1] > 2 * depth[2] && depth[2] > .5, "Thinner outwards: " + Arrays.toString(depth));
        assertEquals(0, depth[3], "Nothing beyond its radius burns");
        assertTrue(Collections.max(rim) - Collections.min(rim) > .4, "The rim is uneven: " + Collections.min(rim) + " to " + Collections.max(rim) + " hexes out");
        // Whatever is burnt can be reached from the middle over burnt ground.
        var open = new ArrayDeque<Integer>(List.of(patch.nextSetBit(0)));
        while (!open.isEmpty()) {
            int i = open.pop();
            if (!patch.get(i)) { continue; }
            patch.clear(i);
            open.addAll(List.of(i - 1, i + 1, i - columns, i + columns));
        }
        assertTrue(patch.isEmpty(), "The patch is connected");
    }

    @Test
    void inVacuumItIsADudAndInThinAirItCharsLighter() {
        assertEquals(0, marks(FuelAirStrength.NONE, 2).size(), "Vacuum: no fuel-air burn at all");
        assertFalse(burnt(FuelAirStrength.NONE).scorchShown());
        int[] full = directory(burnt(FuelAirStrength.FULL)), thin = directory(burnt(FuelAirStrength.HALF));
        assertTrue(Arrays.stream(thin).max().orElseThrow() > 0);
        assertTrue(Arrays.stream(thin).max().orElseThrow() < Arrays.stream(full).max().orElseThrow(),
              "Thin air halves its damage, so it chars lighter");
    }

    /** What a nuclear blast scorched is the same with and without burnt fuel under or over it. */
    @Test
    void itLeavesANuclearBlastsScorchAlone() {
        var nuclear = new GpuGroundDamage.Scorch(BoardGeometry.center(TARGET.translated(2), 0), BoardGeometry.height() * 2,
              BoardGeometry.height() / 2, Vector3.Zero);
        var alone = new GpuGroundDamage();
        alone.update(ground(), 256);
        alone.scorch(nuclear);
        var after = burnt(FuelAirStrength.FULL);
        after.scorch(nuclear);
        var before = new GpuGroundDamage();
        before.update(ground(), 256);
        before.scorch(nuclear);
        burn(before, FuelAirStrength.FULL);
        int[] expected = directory(alone);
        for (var damage : List.of(after, before)) {
            int[] both = directory(damage);
            assertArrayEquals(expected, Arrays.stream(both).map(texel -> texel & ~CHAR).toArray());
            assertArrayEquals(directory(burnt(FuelAirStrength.FULL)), Arrays.stream(both).map(texel -> texel & CHAR).toArray());
        }
    }

    /**
     * The terrain a fuel-air round changes (cleared woods, fires, rubble) shows its change when the fuel lights, a
     * quarter second after landing, not at landing as another shell's does.
     */
    @Test
    void itsTerrainChangesShowAtIgnitionNotAtLanding() {
        ResolvedAttack.Shot highExplosive = new ResolvedAttack.Shot("", Set.of("M_STANDARD"), true, false, 1, 1, true,
              null, null, null, false, 20, false, false, false, null, 20);
        assertEquals(0, terrainShownAfterContact(highExplosive), .04f, "A high-explosive shell's show at landing");
        assertEquals(GpuArtilleryBlast.FUEL_AIR_IGNITION_SECONDS, terrainShownAfterContact(fuelAir()), .04f,
              "A fuel-air round's when its fuel lights");
    }

    /** Seconds of the attack's own clock after the round lands before the terrain it changed shows. */
    private static float terrainShownAfterContact(ResolvedAttack.Shot shot) {
        var attacker = UnitPlaybackFixture.unit(1, 0);
        var target = UnitPlaybackFixture.unit(2, 4);
        var before = UnitPlaybackFixture.scene(attacker, target);
        var tile = BoardScenes.newTile(new Coords(0, 0), 3, -1, false, 0, null, List.of(), List.of());
        var after = new BoardScene(0, 1, 1, List.of(tile), List.of(attacker, target), List.of(), -1, "OFFBOARD",
              List.of());
        var result = new ResolvedAttack(UUID.randomUUID(), ResolvedAttack.Kind.SHOT,
              new UnitLocation(attacker.id(), attacker.location().coords(), 0, 0, 0),
              new UnitLocation(target.id(), target.location().coords(), 0, 0, 0), Targetable.TYPE_HEX_ARTILLERY, 0,
              "ISArrowIV", 4, true, List.of(), shot);
        var playback = new UnitPlayback();
        playback.accept(List.of(new BoardScene.SceneUpdate(before), new BoardScene.Combat(result, attacker, target,
              target.location()), new BoardScene.SceneUpdate(after)), after, ignored -> false);
        for (int step = 0; step < 600; step++) {
            playback.advance(1 / 120f, UnitMotion.Speed.NORMAL);
            UnitAttack attack = playback.attack();
            boolean changed = playback.present(after).tiles().equals(after.tiles());
            if (attack != null && changed) {
                return attack.seconds - attack.contactSeconds;
            }
            assertFalse(changed, "The terrain changed before the attack began");
        }
        throw new AssertionError("The terrain never changed");
    }

    /** The bits of a directory texel that hold how deep fuel has charred the ground. */
    private static final int CHAR = 15 << 20;
    /** Where the round of the patch tests lands, two rings clear of every edge of their board. */
    private static final Coords TARGET = new Coords(4, 4);

    private static BoardScene ground() {
        return BoardScenes.scene(at -> BoardScenes.tile(at, BoardScene.Surface.GRASS, 0, -1, 0));
    }

    private static Coords hexAt(float x, float y) {
        for (int column = -1; column < 11; column++) {
            for (int row = -1; row < 11; row++) {
                var at = new Coords(column, row);
                if (BoardGeometry.contains(at, x, y)) { return at; }
            }
        }
        return new Coords(-9, -9);
    }

    /** The ground of a small board after an Arrow IV's fuel-air round has burnt out on it. */
    private static GpuGroundDamage burnt(FuelAirStrength strength) {
        var damage = new GpuGroundDamage();
        damage.update(ground(), 256);
        burn(damage, strength);
        return damage;
    }

    private static void burn(GpuGroundDamage damage, FuelAirStrength strength) {
        var shot = new ResolvedAttack.Shot("", Set.of("M_FAE"), true, false, 1, 1, true, null, null,
              new UnitLocation(Entity.NONE, TARGET, 0, 0, 0), true, 20, false, false, false, null, 20);
        var blasts = new GpuArtilleryBlast();
        blasts.setFuelAirStrength(strength);
        blasts.detonate(BoardGeometry.center(TARGET, 0), shot, GroundDamagePlaybackTest.shot("ISArrowIV", false, shot), 9);
        blasts.advance(2);
        float reach = BoardGeometry.height() * 40;
        var faces = List.of(new BoardSurface.Face(new Vector3(-reach, -reach, 0), new Vector3(reach, -reach, 0),
              new Vector3(0, reach, 0), BoardSurface.Finish.TOP));
        var level = new BoardTacticalGeometry.Surface(faces, List.of(), faces, List.of(), List.of(), List.of());
        blasts.groundMarks(mark -> damage.impact(ground(), mark, at -> level));
        assertFalse(damage.pending(), "Nothing is left to be painted");
    }

    private static int[] directory(GpuGroundDamage damage) {
        var texels = new int[1][];
        damage.write(true, (layer, bytes) -> {
            if (layer > 0) { return; }
            texels[0] = new int[GpuGroundDamage.TILE_SIZE * GpuGroundDamage.TILE_SIZE];
            for (int i = 0; i < texels[0].length; i++) { texels[0][i] = bytes.getInt(4 * i); }
        });
        return texels[0];
    }

    private static ResolvedAttack.Shot fuelAir() {
        return new ResolvedAttack.Shot("", Set.of("M_FAE"), true, false, 1, 1, true, null, null, null, false, 20, false,
              false, false, null, 20);
    }

    /** The marks an Arrow IV fuel-air round has left {@code seconds} after landing, in the given atmosphere. */
    private static List<GpuGroundDamage.Impact> marks(FuelAirStrength strength, float seconds) {
        var attack = GroundDamagePlaybackTest.shot("ISArrowIV", false, fuelAir());
        var blasts = new GpuArtilleryBlast();
        blasts.setFuelAirStrength(strength);
        blasts.detonate(BoardGeometry.center(attack.event.destination().coords(), 0), fuelAir(), attack, 9);
        blasts.advance(seconds);
        var marks = new ArrayList<GpuGroundDamage.Impact>();
        blasts.groundMarks(marks::add);

        return marks;
    }
}
