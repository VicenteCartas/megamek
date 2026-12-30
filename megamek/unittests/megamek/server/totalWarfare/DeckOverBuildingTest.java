/* Copyright (C) 2026 The MegaMek Team. SPDX-License-Identifier: GPL-3.0-or-later */
package megamek.server.totalWarfare;

import static megamek.common.enums.MoveStepType.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.Vector;
import java.util.stream.Collectors;

import megamek.common.actions.ChargeAttackAction;
import megamek.common.actions.DfaAttackAction;
import megamek.common.actions.LayExplosivesAttackAction;
import megamek.common.board.AllowedDeploymentHelper;
import megamek.common.board.Board;
import megamek.common.board.Coords;
import megamek.common.board.HexStructure;
import megamek.common.enums.BasementType;
import megamek.common.enums.GamePhase;
import megamek.common.equipment.EquipmentType;
import megamek.common.equipment.EquipmentTypeLookup;
import megamek.common.moves.MovePath;
import megamek.common.rolls.TargetRoll;
import megamek.common.units.AirborneDismountRules;
import megamek.common.units.BuildingTarget;
import megamek.common.units.Entity;
import megamek.common.units.EntityMovementType;
import megamek.common.units.IBuilding;
import megamek.common.units.Mek;
import megamek.common.units.Targetable;
import megamek.common.units.Terrains;
import megamek.utils.BoardLoader;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** A bridge deck six levels up, over a building of two levels, over open ground and beside a lower deck. */
class DeckOverBuildingTest {
    /** From north to south: a tower of four levels, its base of two under the deck, the deck alone, a deck one level lower, ground. */
    private static final Coords TOWER = new Coords(5, 4), BASE = new Coords(5, 5), DECK = new Coords(5, 6), LOWER = new Coords(5, 7), GROUND = new Coords(5, 8);

    @BeforeAll static void equipment() { EquipmentType.initializeTypes(); }

    private static DeckGame game(int level) {
        StringBuilder text = new StringBuilder("size 12 12\n");
        for (int y = 1; y <= 12; y++) {
            for (int x = 1; x <= 12; x++) {
                text.append("hex %02d%02d %d \"%s\" \"\"\n".formatted(x, y, level, x != 6 ? "" : switch (y) {
                    case 5 -> "building:2:8;bldg_elev:4;bldg_cf:60;bldg_basement_type:1";
                    case 6 -> "building:2:1;bldg_elev:2;bldg_cf:60;bldg_armor:4;bldg_basement_type:1;bridge:2:8;bridge_elev:6;bridge_cf:60";
                    case 7 -> "bridge:2:9;bridge_elev:6;bridge_cf:60";
                    case 8 -> "bridge:2:9;bridge_elev:5;bridge_cf:60";
                    default -> "";
                }));
            }
        }
        return new DeckGame(BoardLoader.initializeBoard(text.append("end\n").toString()));
    }

    /** From north to south: the bank, a bridge of two hexes over deep water, a house of two levels between bank and river. */
    private static final Coords BANK = new Coords(5, 2), SPAN = new Coords(5, 3), END = new Coords(5, 4), HOUSE = new Coords(5, 5);

    /** The deck lies at level 2, the bank and everything around at {@code bank}. */
    private static DeckGame river(int bank) {
        StringBuilder text = new StringBuilder("size 12 12\n");
        for (int y = 1; y <= 12; y++) {
            for (int x = 1; x <= 12; x++) {
                int row = x == 6 ? y : 0;
                text.append("hex %02d%02d %d \"%s\" \"\"\n".formatted(x, y, row == 4 || row == 5 ? 0 : row == 6 ? 1 : bank, switch (row) {
                    case 4, 5 -> "water:2;bridge:2:9;bridge_elev:2;bridge_cf:90";
                    case 6 -> "building:2:0;bldg_elev:2;bldg_cf:90;bldg_basement_type:1";
                    default -> "";
                }));
            }
        }
        return new DeckGame(BoardLoader.initializeBoard(text.append("end\n").toString()));
    }

    /** A board on level 0 with the terrain from north to south in its middle column, x 2. */
    private static DeckGame column(String... terrain) {
        StringBuilder text = new StringBuilder("size 5 " + terrain.length + "\n");
        for (int y = 1; y <= terrain.length; y++) {
            for (int x = 1; x <= 5; x++) { text.append("hex %02d%02d 0 \"%s\" \"\"\n".formatted(x, y, x == 3 ? terrain[y - 1] : "")); }
        }
        return new DeckGame(BoardLoader.initializeBoard(text.append("end\n").toString()));
    }

    private static IBuilding structure(Board board, Coords at, boolean bridge) {
        return Collections.list(board.getBuildings()).stream().filter(b -> b.isIn(at) && (b.getBldgClass() == IBuilding.BRIDGE) == bridge)
              .findFirst().orElseThrow();
    }

    private static void collapse(DeckGame play, Coords at, boolean bridge) {
        IBuilding falling = structure(play.board, at, bridge);
        falling.setCurrentCF(0, at);
        play.manager.collapseBuilding(falling, play.game.getPositionMapMulti(), at, new Vector<>());
    }

    private static List<Integer> deployments(DeckGame play, Entity unit, Coords at) {
        return new AllowedDeploymentHelper(unit, at, play.board, play.board.getHex(at), play.game).findAllowedElevations().stream()
              .map(option -> option.elevation()).sorted().toList();
    }

    @Test void theDeckAndTheBuildingAreTwoStructures() {
        Board board = game(0).board;
        IBuilding building = structure(board, BASE, false), deck = structure(board, BASE, true);
        assertNotEquals(building.getId(), deck.getId());
        assertEquals(4, building.getArmor(BASE));
        assertEquals(0, deck.getArmor(BASE), "The armor is the building's");
        assertEquals(BasementType.NONE, deck.getBasement(BASE));
        assertSame(building, board.getBuildingAt(BASE));
    }

    @Test void everyHexOfABuildingHasItsOwnHeight() {
        IBuilding building = structure(game(0).board, BASE, false);
        assertEquals(List.of(4, 2), List.of(building.getHeight(TOWER), building.getHeight(BASE)));
    }

    @Test void whatFallsLeavesTheOtherStandingAndItsOwnRuin() {
        var play = game(0);
        collapse(play, BASE, false);
        var hex = play.board.getHex(BASE);
        assertFalse(hex.containsTerrain(Terrains.BUILDING)); assertTrue(hex.containsTerrain(Terrains.BRIDGE));
        assertNotNull(hex.getRuin(Terrains.BUILDING)); assertNull(hex.getRuin(Terrains.BRIDGE));

        play = game(0);
        collapse(play, BASE, true);
        hex = play.board.getHex(BASE);
        assertTrue(hex.containsTerrain(Terrains.BUILDING)); assertFalse(hex.containsTerrain(Terrains.BRIDGE));
        assertNotNull(hex.getRuin(Terrains.BRIDGE)); assertNull(hex.getRuin(Terrains.BUILDING));
        assertEquals(60, structure(play.board, BASE, false).getCurrentCF(BASE));
    }

    @Test void betweenTheRoofAndTheDeckIsOnlyAir() {
        var play = game(1); var mek = play.mek(BASE, 0);
        for (int elevation = 0; elevation <= 7; elevation++) {
            assertEquals(List.of(0, 2, 6).contains(elevation), mek.isElevationValid(elevation, play.board.getHex(BASE)), "elevation " + elevation);
        }
        assertEquals(List.of(0, 2, 6), deployments(play, play.mek(GROUND, 0), BASE), "A Mek stands on no floor between");
        assertEquals(List.of(0, 1, 2, 6), deployments(play, play.infantry(GROUND, 0), BASE));
        assertEquals(List.of(0, 6), deployments(play, play.mek(GROUND, 0), DECK));
        assertEquals(List.of(0, 6), deployments(play, play.tank(GROUND, 0), DECK));
    }

    @Test void aDeckCarriesOnOverABuilding() {
        for (var climb : List.of(CLIMB_MODE_ON, CLIMB_MODE_OFF)) {
            var play = game(1); var mek = play.mek(LOWER, 5);
            MovePath path = play.path(mek, 0, climb, FORWARDS, FORWARDS);
            assertTrue(path.isMoveLegal());
            assertEquals(BASE, path.getFinalCoords()); assertEquals(6, path.getFinalElevation());
        }
    }

    @Test void aStepOffTheDeckAndOneFromUnderItLeadOntoTheRoofBesideThem() {
        for (int from : new int[] { 6, 2 }) {
            var play = game(1); MovePath path = play.path(play.mek(BASE, from), 0, CLIMB_MODE_ON, FORWARDS);
            assertTrue(path.isMoveLegal(), "from " + from);
            assertEquals(TOWER, path.getFinalCoords()); assertEquals(4, path.getFinalElevation(), "from " + from);
        }
    }

    @Test void aBuildingIsEnteredTheSameOnHighGround() {
        for (int level : new int[] { 0, 1, 3 }) {
            var play = game(level); Coords beside = BASE.translated(5);
            MovePath path = play.path(play.mek(beside, 0), 2, CLIMB_MODE_ON, FORWARDS);
            assertTrue(path.isMoveLegal());
            assertEquals(BASE, path.getFinalCoords()); assertEquals(2, path.getFinalElevation(), "To the roof, ground level " + level);
            // The tower's roof is out of a tank's reach: it drives in. (The base has armor, which lets only infantry in.)
            path = play.path(play.tank(TOWER.translated(5), 0), 2, CLIMB_MODE_ON, FORWARDS);
            assertTrue(path.isMoveLegal(), "ground level " + level);
            assertEquals(TOWER, path.getFinalCoords()); assertEquals(0, path.getFinalElevation(), "ground level " + level);
        }
    }

    /**
     * TW p. 167: all units can enter a building at ground level, here one level below them or above; that is within everybody's
     * reach (TW p. 48). Climb mode leads a Mek to the roof instead.
     */
    @Test void aBuildingIsEnteredOnTheGroundFloorFromHigherAndLowerGround() {
        for (int bank : new int[] { 0, 2 }) {
            for (var climb : List.of(CLIMB_MODE_ON, CLIMB_MODE_OFF)) {
                var play = river(bank); Entity tank = play.tank(HOUSE.translated(5), 0), mek = play.mek(HOUSE.translated(4), 0);
                for (Entity unit : climb == CLIMB_MODE_ON ? List.of(tank) : List.of(tank, mek)) {
                    MovePath path = play.path(unit, unit == mek ? 1 : 2, climb, FORWARDS);
                    String what = unit.getClass().getSimpleName() + " from " + bank + ", " + climb;
                    assertTrue(path.isMoveLegal(), what); assertEquals(HOUSE, path.getFinalCoords());
                    assertEquals(0, path.getFinalElevation(), what);
                }
            }
        }
    }

    /** Core p. 134: no Mek steps from a roof into a building. */
    @Test void noMekStepsFromARoofIntoABuilding() {
        var play = game(0);
        assertFalse(play.path(play.mek(BASE, 2), 0, CLIMB_MODE_OFF, FORWARDS).isMoveLegal());
    }

    /**
     * From the deck at level 2 into the house on level 1: neither the water beneath nor the lower ground counts. Straight ahead lies
     * an upper floor, where only infantry may stand; everybody else comes in on the ground floor (Core p. 132).
     */
    @Test void aBridgeLeadsStraightIntoABuilding() {
        for (var climb : List.of(CLIMB_MODE_ON, CLIMB_MODE_OFF)) {
            var play = river(2);
            for (Entity unit : List.of(play.tank(END, 2), play.infantry(END, 2), play.mek(END, 2))) {
                MovePath path = play.path(unit, 3, climb, FORWARDS);
                String what = unit.getClass().getSimpleName() + ", " + climb;
                assertTrue(path.isMoveLegal(), what); assertEquals(HOUSE, path.getFinalCoords());
                assertEquals(unit.isVehicle() ? 0 : climb == CLIMB_MODE_ON ? 2 : unit.isMek() ? 0 : 1, path.getFinalElevation(), what);
            }
        }
    }

    @Test void withClimbModeOffAUnitStaysOnItsBridgeButDoesNotClimbAHigherOne() {
        var play = column("bridge:2:9;bridge_elev:0;bridge_cf:90", "bridge:2:9;bridge_elev:1;bridge_cf:90", "bridge:2:9;bridge_elev:1;bridge_cf:90");
        assertEquals(0, play.path(play.tank(new Coords(2, 0), 0), 3, CLIMB_MODE_OFF, FORWARDS).getFinalElevation());
        assertEquals(1, play.path(play.tank(new Coords(2, 1), 1), 3, CLIMB_MODE_OFF, FORWARDS).getFinalElevation());
    }

    @Test void whoFallsWhileCrossingABridgeFallsOnItWhateverTheClimbMode() {
        for (boolean climb : new boolean[] { true, false }) {
            var play = river(2); var mek = play.mek(SPAN, 2); mek.setClimbMode(climb);
            play.manager.doEntityFallsInto(mek, 2, SPAN, END, mek.getBasePilotingRoll(), true);
            assertEquals(END, mek.getPosition()); assertEquals(2, mek.getElevation()); assertTrue(mek.isProne());

            // Onto the bank as high as the deck: a fall of no levels, 5 points for 50 tons (TW p. 68).
            play = river(2); mek = play.mek(SPAN, 2); mek.setClimbMode(climb);
            play.manager.doEntityFallsInto(mek, 2, SPAN, BANK, mek.getBasePilotingRoll(), true);
            assertEquals(BANK, mek.getPosition()); assertEquals(0, mek.getElevation());
            verify(play.manager, times(1)).damageEntity(eq(mek), any(), eq(5));
        }
        // From the bank as high as the deck: the riverbed four levels down is no step, so climb mode off falls onto the deck too.
        for (boolean climb : new boolean[] { true, false }) {
            var play = river(2); var mek = play.mek(BANK, 0); mek.setClimbMode(climb);
            play.manager.doEntityFallsInto(mek, 0, BANK, SPAN, mek.getBasePilotingRoll(), true);
            assertEquals(SPAN, mek.getPosition()); assertEquals(2, mek.getElevation());
            verify(play.manager, times(1)).damageEntity(eq(mek), any(), eq(5));
        }
        // Into the house, whose ground lies one level under the deck: its roof is a step up, its ground floor one down.
        for (boolean climb : new boolean[] { true, false }) {
            var play = river(2); var mek = play.mek(END, 2); mek.setClimbMode(climb);
            play.manager.doEntityFallsInto(mek, 2, END, HOUSE, mek.getBasePilotingRoll(), true);
            assertEquals(climb ? END : HOUSE, mek.getPosition()); assertEquals(climb ? 2 : 0, mek.getElevation());
            verify(play.manager, times(2)).damageEntity(eq(mek), any(), eq(5));
        }
        // From the house's ground floor up to the deck: back to that floor.
        var inside = river(2); var climber = inside.mek(HOUSE, 0); climber.setClimbMode(true);
        inside.manager.doEntityFallsInto(climber, 0, HOUSE, END, climber.getBasePilotingRoll(), true);
        assertEquals(HOUSE, climber.getPosition()); assertEquals(0, climber.getElevation());
        verify(inside.manager, times(2)).damageEntity(eq(climber), any(), eq(5));
        // On the way up to the deck, one level over the bank: back onto the bank.
        var play = river(1); var mek = play.mek(BANK, 0); mek.setClimbMode(true);
        play.manager.doEntityFallsInto(mek, 0, BANK, SPAN, mek.getBasePilotingRoll(), true);
        assertEquals(BANK, mek.getPosition()); assertEquals(0, mek.getElevation());
        verify(play.manager, times(2)).damageEntity(eq(mek), any(), eq(5));
    }

    @Test void whoIsPushedAlongABridgeStaysOutOfTheWater() {
        for (boolean climb : new boolean[] { true, false }) {
            for (Coords from : List.of(BANK, SPAN)) {
                var play = river(2); int elevation = from == SPAN ? 2 : 0;
                for (Entity unit : List.of(play.mek(from, elevation), play.tank(from, elevation), play.infantry(from, elevation))) {
                    unit.setClimbMode(climb);
                    play.manager.doEntityDisplacement(unit, from, from.translated(3), null);
                    assertEquals(from.translated(3), unit.getPosition()); assertEquals(2, unit.getElevation());
                    assertFalse(unit.isDoomed() || unit.isDestroyed(), unit.getClass().getSimpleName() + " from " + from);
                    play.game.removeEntity(unit.getId(), 0);
                }
            }
        }
    }

    /** The ground beneath the deck is a step for the Mek with climb mode off, and yet it is pushed from roof height. */
    @Test void whoIsPushedFromARoofOntoABridgeAsHighStaysUp() {
        for (boolean climb : new boolean[] { true, false }) {
            var play = column("building:2:0;bldg_elev:2;bldg_cf:90;bldg_basement_type:1", "bridge:2:8;bridge_elev:2;bridge_cf:90", "");
            var mek = play.mek(new Coords(2, 0), 2); mek.setClimbMode(climb);
            play.manager.doEntityDisplacement(mek, new Coords(2, 0), new Coords(2, 1), null);
            assertEquals(new Coords(2, 1), mek.getPosition()); assertEquals(2, mek.getElevation()); assertFalse(mek.isProne());
        }
    }

    /** Three levels down is no step: the deck catches the unit as a roof does (Core p. 53, bridges follow the rules of buildings). */
    @Test void whoIsPushedOffAHighBankLandsOnTheBridge() {
        for (boolean climb : new boolean[] { true, false }) {
            var play = river(5);
            for (Entity unit : List.of(play.mek(BANK, 0), play.tank(BANK, 0), play.infantry(BANK, 0))) {
                unit.setClimbMode(climb);
                play.manager.doEntityDisplacement(unit, BANK, SPAN, null);
                assertEquals(SPAN, unit.getPosition()); assertEquals(2, unit.getElevation());
                assertFalse(unit.isDoomed() || unit.isDestroyed(), unit.getClass().getSimpleName());
                if (unit.isMek()) { verify(play.manager, times(4)).damageEntity(eq(unit), any(), eq(5)); }
                play.game.removeEntity(unit.getId(), 0);
            }
        }
    }

    /** Two decks that do not meet: no step leads from the upper one to the other, for a tank not even two levels down. */
    @Test void whoDropsFromADeckOntoALowerOneBesideItLandsOnIt() {
        Coords upper = new Coords(2, 0), lower = new Coords(2, 1);
        for (boolean climb : new boolean[] { true, false }) {
            for (boolean push : new boolean[] { true, false }) {
                var play = column("bridge:2:9;bridge_elev:3;bridge_cf:90", "bridge:2:18;bridge_elev:1;bridge_cf:90");
                for (Entity unit : List.of(play.mek(upper, 3), play.tank(upper, 3), play.infantry(upper, 3))) {
                    unit.setClimbMode(climb);
                    if (push) {
                        play.manager.doEntityDisplacement(unit, upper, lower, null);
                    } else {
                        play.manager.doEntityFallsInto(unit, 3, upper, lower, unit.getBasePilotingRoll(), true);
                    }
                    assertEquals(lower, unit.getPosition());
                    assertEquals(1, unit.getElevation(), unit.getClass().getSimpleName() + (climb ? " climbs" : "") + (push ? " pushed" : ""));
                    play.game.removeEntity(unit.getId(), 0);
                }
            }
        }
    }

    /** Climb mode names the roof three levels up, which no step reaches: the fall ends on the ground floor, on the deck's level. */
    @Test void aFallFromABridgeIntoATallBuildingEndsOnItsGroundFloor() {
        for (boolean climb : new boolean[] { true, false }) {
            var play = column("bridge:2:9;bridge_elev:0;bridge_cf:90", "building:2:0;bldg_elev:3;bldg_cf:90;bldg_basement_type:1");
            var mek = play.mek(new Coords(2, 0), 0); mek.setClimbMode(climb);
            play.manager.doEntityFallsInto(mek, 0, new Coords(2, 0), new Coords(2, 1), mek.getBasePilotingRoll(), true);
            assertEquals(new Coords(2, 1), mek.getPosition()); assertEquals(0, mek.getElevation());
            verify(play.manager, times(1)).damageEntity(eq(mek), any(), eq(5));
        }
    }

    /** Down from the bank two levels over the riverbed, with boosters for one: the fall ends where the jump came down. */
    @Test void aBoosterJumpOntoADeckEndsOnIt() {
        var play = river(2); var mek = play.mek(BANK, 0);
        DeckGame.mount(mek, EquipmentTypeLookup.MECHANICAL_JUMP_BOOSTER, Mek.LOC_LEFT_LEG);
        MovePath path = play.path(mek, 3, CLIMB_MODE_ON, START_JUMP, JUMP_MEK_MECHANICAL_BOOSTER, FORWARDS);
        assertTrue(path.isMoveLegal()); assertEquals(2, path.getFinalElevation()); assertTrue(path.shouldMechanicalJumpCauseFallDamage());
        new MovePathHandler(play.manager, mek, path, null).processMovement();
        assertTrue(mek.isProne()); assertEquals(SPAN, mek.getPosition()); assertEquals(2, mek.getElevation());
    }

    @Test void aVTOLUnderADeckFliesAndOneOnItHasLanded() {
        var play = game(3); var vtol = play.vtol(DECK, 3);
        assertTrue(vtol.canGoUp(3, DECK, 0), "The clearance counts from the hex's ground");
        assertFalse(vtol.canGoUp(5, DECK, 0));
        assertTrue(AirborneDismountRules.isCarrierAirborne(vtol, play.board.getHex(DECK), 3));
        assertFalse(AirborneDismountRules.isCarrierAirborne(vtol, play.board.getHex(DECK), 6));
        assertEquals(6, AirborneDismountRules.dismountElevation(play.mek(GROUND, 0), play.board.getHex(DECK), 8), "Onto the deck, not under it");
        assertEquals(0, AirborneDismountRules.dismountElevation(play.mek(GROUND, 0), play.board.getHex(DECK), 3));

        vtol.setElevation(6);
        assertFalse(play.path(vtol, 0, FORWARDS).isMoveLegal(), "It takes off first");
        assertTrue(play.path(vtol, 0, UP, FORWARDS).isMoveLegal());
    }

    @Test void aFallOnTheDeckStaysThereAndOneBesideItPassesIt() {
        var play = game(1); var mek = play.mek(BASE, 6);
        play.manager.doEntityFallsInto(mek, 6, BASE, BASE, mek.getBasePilotingRoll(), true);
        assertEquals(6, mek.getElevation()); assertTrue(mek.isProne());

        // Off the tower's roof into the hex under the deck: past it, down to the ground beneath.
        play = game(1); mek = play.mek(TOWER, 4); mek.setClimbMode(false);
        play.manager.doEntityFallsInto(mek, 4, TOWER, DECK, mek.getBasePilotingRoll(), true);
        assertEquals(0, mek.getElevation());
    }

    @Test void aStepDownFromDeckToDeckIsNoFall() {
        var play = game(1); var mek = play.mek(DECK, 6);
        play.manager.doEntityDisplacement(mek, DECK, LOWER, null);
        assertEquals(LOWER, mek.getPosition()); assertEquals(5, mek.getElevation()); assertFalse(mek.isProne());
        verify(play.manager, never()).damageEntity(eq(mek), any(), anyInt());
    }

    @Test void walkingBackwardsDownADeckFallsOntoTheLowerOne() {
        var play = game(1); var mek = play.mek(DECK, 6);
        MovePath path = play.path(mek, 0, CLIMB_MODE_ON, BACKWARDS);
        assertTrue(path.isMoveLegal()); assertEquals(5, path.getFinalElevation());
        mek.getCrew().setPiloting(20, 0);
        new MovePathHandler(play.manager, mek, path, null).processMovement();
        assertTrue(mek.isProne());
        assertEquals(LOWER, mek.getPosition()); assertEquals(5, mek.getElevation());
        verify(play.manager).doEntityFallsInto(eq(mek), eq(5), eq(LOWER), eq(LOWER), any(), eq(true));
    }

    @Test void aBuildingThatFallsUnderADeckTakesOnlyItsOwnDown() {
        var play = game(1); var inside = play.mek(BASE, 1); var above = play.mek(BASE, 6);
        collapse(play, BASE, false);
        assertEquals(0, inside.getElevation()); assertEquals(6, above.getElevation());

        // The deck comes down on the roof: who stood on it, too.
        play = game(1); inside = play.mek(BASE, 1); above = play.mek(BASE, 6);
        collapse(play, BASE, true);
        assertEquals(1, inside.getElevation()); assertEquals(2, above.getElevation());
        verify(play.manager, never()).damageEntity(eq(inside), any(), anyInt());
    }

    @Test void theBridgeFactorOptionLeavesTheBuildingBeneathAlone() {
        Board board = game(0).board;
        board.setBridgeCF(20);
        assertEquals(20, structure(board, BASE, true).getCurrentCF(BASE)); assertEquals(20, structure(board, DECK, true).getCurrentCF(DECK));
        assertEquals(60, structure(board, BASE, false).getCurrentCF(BASE));
    }

    @Test void aShotNamesEachOfTheHexsStructuresWhenThatOneFalls() {
        for (boolean deckFirst : new boolean[] { false, true }) {
            var play = game(1); var shooter = play.mek(GROUND, 0);
            for (boolean deck : new boolean[] { deckFirst, !deckFirst }) {
                assertEquals(Set.of(new HexStructure(BASE, 0, deck)), play.namedByShot(shooter, structure(play.board, BASE, deck), BASE)
                      .stream().filter(named -> named.coords().equals(BASE)).collect(Collectors.toSet()));
            }
        }
    }

    @Test void theDeckAndTheBuildingEachCarryTheirOwnUnits() {
        var play = game(1); play.mek(BASE, 1); play.mek(BASE, 6);
        for (boolean bridge : new boolean[] { false, true }) {
            assertFalse(play.manager.checkForCollapse(structure(play.board, BASE, bridge), BASE, false, new Vector<>()), "50 tons on CF 60, deck " + bridge);
        }
        play.mek(BASE, 6);
        assertFalse(play.manager.checkForCollapse(structure(play.board, BASE, false), BASE, false, new Vector<>()));
        assertTrue(play.manager.checkForCollapse(structure(play.board, BASE, true), BASE, false, new Vector<>()));
    }

    @Test void aSkidUnderAHigherDeckGoesOnBeneathIt() {
        var play = game(1); var tank = play.tank(GROUND, 0);
        MovePath path = play.path(tank, 0, FORWARDS);
        assertDoesNotThrow(() -> play.manager.processSkid(tank, GROUND, 0, 0, 1, path.getLastStep(), EntityMovementType.MOVE_RUN));
        assertEquals(LOWER, tank.getPosition()); assertEquals(0, tank.getElevation());
    }

    @Test void deathFromAboveComesDownOnTheTargetsDeck() {
        var play = game(1); var target = play.mek(DECK, 6); target.setOwner(play.enemy());
        var attacker = play.mek(GROUND, 0);
        MovePath path = play.path(attacker, 0, CLIMB_MODE_OFF, START_JUMP, FORWARDS);
        path.addStep(DFA, target);
        assertEquals(7, path.getFinalElevation(), "One level above the target");
        // As the movement leaves it; hit or miss, it comes down in the target's hex.
        attacker.setElevation(7);
        var attack = new DfaAttackAction(attacker.getId(), target.getTargetType(), target.getId(), DECK);
        attacker.setDisplacementAttack(attack);
        play.game.addDisplacementAttack(attack);
        play.game.setPhase(GamePhase.PHYSICAL);
        play.manager.resolvePhysicalAttacks();
        assertFalse(attacker.isMakingDfa());
        assertEquals(DECK, attacker.getPosition()); assertEquals(6, attacker.getElevation());
        assertNotEquals(DECK, target.getPosition(), "It is pushed away");
    }

    @Test void aCrashingUnitBringsBothStructuresDown() {
        var play = game(1); var fighter = play.fighter(BASE);
        fighter.getCrew().setUnconscious(true);
        play.manager.processCrash(fighter, 2, BASE);
        assertFalse(play.board.getHex(BASE).containsTerrain(Terrains.BUILDING)); assertFalse(play.board.getHex(BASE).hasBridge());
    }

    @Test void aChargeStaysOnItsOwnLevel() {
        var play = game(1); play.enemy(); var attacker = play.mek(DECK, 6); var target = play.mek(LOWER, 5); target.setOwner(play.game.getPlayer(1)); target.setDone(true);
        var charge = new ChargeAttackAction(attacker, target);
        assertNotEquals(TargetRoll.IMPOSSIBLE, charge.toHit(play.game, target, DECK, 6, EntityMovementType.MOVE_RUN, false, false).getValue(), "One level down the deck");
        target.setElevation(0);
        assertEquals(TargetRoll.IMPOSSIBLE, charge.toHit(play.game, target, DECK, 6, EntityMovementType.MOVE_RUN, false, false).getValue(), "It is beneath the deck");
    }

    @Test void aMekBracesAgainstWhatIsOneLevelAboveItsFeet() {
        var play = game(1);
        for (int elevation : new int[] { 5, 0 }) {
            MovePath path = play.path(play.mek(LOWER, elevation), 0, CLIMB_MODE_ON);
            assertEquals(elevation == 5, path.isValidPositionForBrace(path.getLastStep()), "The deck's step, from elevation " + elevation);
        }
    }

    @Test void demolitionChargesGoWhereThePlatoonStands() {
        for (int elevation : new int[] { 6, 1 }) {
            var play = game(1); var platoon = play.infantry(BASE, elevation);
            platoon.turnsLayingExplosives = LayExplosivesAttackAction.MAX_TURNS_LAYING_EXPLOSIVES;
            play.manager.checkLayExplosives();
            assertEquals(elevation == 6 ? 1 : 0, structure(play.board, BASE, true).getDemolitionCharges().size(), "On the deck, from elevation " + elevation);
            assertEquals(elevation == 6 ? 0 : 1, structure(play.board, BASE, false).getDemolitionCharges().size(), "In the building, from elevation " + elevation);
        }
    }

    @Test void landingsEndOnTheDeckOrOnWhatIsBeneathIt() {
        for (int from : new int[] { 8, 3 }) {
            var play = game(1); var glider = play.protoMek(DECK, from);
            play.manager.landGliderPM(glider, DECK, from, 0);
            assertEquals(from == 8 ? 6 : 0, glider.getElevation(), "A glider from " + from);
        }
        var play = game(1); var vtol = play.vtol(DECK, 3);
        new AirborneVehicleCrashHandler(play.manager).forceLandVTOLorWiGE(vtol);
        assertEquals(0, vtol.getElevation(), "Landed or crashed on the ground, not in the air");
    }

    @Test void aWiGEOverACollapsedRoofStaysBeneathTheDeck() {
        var play = game(1); var wige = play.wige(BASE, 3);
        collapse(play, BASE, false);
        assertEquals(1, wige.getElevation());
    }

    @Test void theBuildingIsATargetAtItsOwnHeight() {
        var play = game(1); var building = new BuildingTarget(BASE, play.board, Targetable.TYPE_BUILDING);
        assertEquals(List.of(0, 1), List.of(building.getElevation(), building.getHeight()));
    }

    @Test void whatADescentLeavesOverTheDeckStandsOnIt() throws Exception {
        var play = game(1); var carrier = play.vtol(BASE, 9); var passenger = play.infantry(GROUND, 0);
        passenger.setMovementMode(megamek.common.units.EntityMovementMode.INF_LEG);
        carrier.addTransporter(new megamek.common.units.InfantryCompartment(20)); carrier.load(passenger, false);
        passenger.setPosition(null);
        assertTrue(play.manager.unloadUnit(carrier, passenger, BASE, 0, 9));
        assertEquals(6, passenger.getElevation());
    }
}
