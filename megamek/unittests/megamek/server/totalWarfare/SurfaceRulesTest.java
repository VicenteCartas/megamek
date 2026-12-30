/* Copyright (C) 2026 The MegaMek Team. SPDX-License-Identifier: GPL-3.0-or-later */
package megamek.server.totalWarfare;

import static megamek.common.enums.MoveStepType.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.Vector;
import java.util.stream.Collectors;

import megamek.common.Hex;
import megamek.common.Player;
import megamek.common.actions.DfaAttackAction;
import megamek.common.board.AllowedDeploymentHelper;
import megamek.common.board.Board;
import megamek.common.board.Coords;
import megamek.common.board.DeploymentElevationType;
import megamek.common.board.ElevationOption;
import megamek.common.board.HexStructure;
import megamek.common.board.SurfaceDemo;
import megamek.common.compute.Compute;
import megamek.common.enums.MoveStepType;
import megamek.common.equipment.EquipmentType;
import megamek.common.moves.MovePath;
import megamek.common.pathfinder.ShortestPathFinder;
import megamek.common.rolls.TargetRoll;
import megamek.common.units.BuildingTarget;
import megamek.common.units.Entity;
import megamek.common.units.Targetable;
import megamek.common.units.Terrain;
import megamek.common.units.Terrains;
import megamek.common.units.WallRules;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** What units do on, under and beside the walkable surface of an authored building ({@link SurfaceDemo}), on ground of level 3. */
class SurfaceRulesTest {
    private static final Coords ANCHOR = new Coords(8, 8), TOWER = SurfaceDemo.tower(ANCHOR);
    private static final Coords NORTH = SurfaceDemo.deck(ANCHOR).get(1), SOUTH = SurfaceDemo.deck(ANCHOR).get(2), EAST = SurfaceDemo.deck(ANCHOR).get(3);
    /** Open ground beside the deck: west of the anchor's base, and east of the highest hex. */
    private static final Coords WEST = ANCHOR.translated(4), OUTSIDE = EAST.translated(2);

    @BeforeAll static void equipment() { EquipmentType.initializeTypes(); }

    private static DeckGame play() { return new DeckGame(SurfaceDemo.board(18, 18, 3, ANCHOR)); }

    private static Map<Integer, DeploymentElevationType> options(DeckGame play, Entity unit, Coords at) {
        return new AllowedDeploymentHelper(unit, at, play.board, play.board.getHex(at), play.game).findAllowedElevations().stream()
              .collect(Collectors.toMap(ElevationOption::elevation, ElevationOption::type));
    }

    /** Where each path of the unit's search ends, as the movement display gets them for its envelope. */
    private static Map<Coords, Set<Integer>> envelope(DeckGame play, Entity unit, int mp, MoveStepType... first) {
        ShortestPathFinder finder = ShortestPathFinder.newInstanceOfOneToAll(mp, FORWARDS, play.game);
        finder.run(play.path(unit, 0, first));
        var ends = new HashMap<Coords, Set<Integer>>();
        for (MovePath path : finder.getAllComputedPathsUncategorized()) {
            if (path.isMoveLegal()) { ends.computeIfAbsent(path.getFinalCoords(), at -> new java.util.TreeSet<>()).add(path.getFinalElevation()); }
        }
        return ends;
    }

    @Test void deploymentOffersTheSurfaceAsALevelOfItsOwn() {
        var play = play();
        for (Entity unit : List.of(play.mek(WEST, 0), play.infantry(WEST, 0))) {
            // Infantry on the base's upper floor, too, and nobody between the roof and the deck.
            assertEquals(unit.isInfantry() ? Set.of(0, 1, 2, 5) : Set.of(0, 2, 5), options(play, unit, ANCHOR).keySet());
            assertEquals(DeploymentElevationType.UPPER_SURFACE, options(play, unit, ANCHOR).get(5));
            assertEquals(Map.of(0, DeploymentElevationType.ON_GROUND, 7, DeploymentElevationType.UPPER_SURFACE), options(play, unit, NORTH));
        }
        assertEquals(Map.of(0, DeploymentElevationType.ON_GROUND, 8, DeploymentElevationType.UPPER_SURFACE), options(play, play.tank(WEST, 0), EAST));
        assertNotEquals("DeploymentDisplay.deployElevation.UPPER_SURFACE", megamek.client.ui.Messages.getString("DeploymentDisplay.deployElevation.UPPER_SURFACE"));
    }

    @Test void walkingOnTheSurfaceFollowsItsSlope() {
        for (var climb : List.of(CLIMB_MODE_ON, CLIMB_MODE_OFF)) {
            var play = play(); var mek = play.mek(ANCHOR, 5);
            // Up two levels, along the ridge's edge, up one, and back down.
            MovePath up = play.path(mek, 1, climb, FORWARDS, TURN_RIGHT, FORWARDS);
            assertTrue(up.isMoveLegal());
            assertEquals(EAST, up.getFinalCoords()); assertEquals(8, up.getFinalElevation());
            mek.setPosition(EAST); mek.setElevation(8);
            MovePath down = play.path(mek, 4, climb, FORWARDS, TURN_RIGHT, FORWARDS);
            assertEquals(ANCHOR, down.getFinalCoords()); assertEquals(5, down.getFinalElevation()); assertTrue(down.isMoveLegal());
            // No pavement: two hexes and two levels, one hex and one level, one turn.
            assertEquals(2 + 3 + 1, up.getMpUsed());
            assertFalse(up.getLastStep().isPavementStep());
        }
        var play = play(); var tank = play.tank(NORTH, 7);
        assertTrue(play.path(tank, 2, FORWARDS).isMoveLegal()); assertEquals(8, play.path(tank, 2, FORWARDS).getFinalElevation());
        assertFalse(play.path(tank, 4, FORWARDS).isMoveLegal(), "A tank takes one level at a time");
    }

    @Test void theRimIsAnEdgeLikeAnyOther() {
        var play = play(); var mek = play.mek(TOWER, 4);
        MovePath onto = play.path(mek, 2, CLIMB_MODE_ON, FORWARDS);
        assertTrue(onto.isMoveLegal()); assertEquals(5, onto.getFinalElevation());
        mek.setPosition(ANCHOR); mek.setElevation(5);
        MovePath back = play.path(mek, 5, CLIMB_MODE_ON, FORWARDS);
        assertTrue(back.isMoveLegal()); assertEquals(4, back.getFinalElevation());
        assertFalse(play.path(mek, 4, CLIMB_MODE_ON, FORWARDS).isMoveLegal(), "Five levels down");
        // Its own building's roof lies beneath the deck, three levels down: no step.
        mek.setPosition(EAST); mek.setElevation(8);
        assertFalse(play.path(mek, 2, CLIMB_MODE_ON, FORWARDS).isMoveLegal());
    }

    @Test void beneathTheSurfaceIsOpenGround() {
        for (var climb : List.of(CLIMB_MODE_ON, CLIMB_MODE_OFF)) {
            var play = play(); play.mek(EAST, 8);
            for (Entity unit : List.of(play.mek(OUTSIDE, 0), play.tank(OUTSIDE, 0))) {
                MovePath under = play.path(unit, 5, climb, FORWARDS, FORWARDS);
                assertTrue(under.isMoveLegal());
                for (var step : under.getStepVector()) { assertEquals(0, step.getElevation()); }
                assertNull(Compute.stackingViolation(play.game, unit, 0, EAST, null, false, false), "One above, one beneath");
                unit.setDestroyed(true); play.game.removeEntity(unit.getId(), 0);
            }
        }
    }

    @Test void jumpsReachTheSurfaceFromTheGroundAndFromTheRoofs() {
        var play = play(); var mek = play.mek(TOWER, 4);
        var ends = envelope(play, mek, 6, START_JUMP);
        assertEquals(Set.of(5), ends.get(ANCHOR)); assertEquals(Set.of(7), ends.get(NORTH)); assertEquals(Set.of(8), ends.get(EAST));
        // From the ground: five levels up to the deck's low side, not seven.
        mek.setPosition(WEST); mek.setElevation(0);
        ends = envelope(play, mek, 6, CLIMB_MODE_ON, START_JUMP);
        assertEquals(Set.of(5), ends.get(ANCHOR)); assertNull(ends.get(NORTH), "Not over the low side and down through the high one");
        ends = envelope(play, mek, 6, CLIMB_MODE_OFF, START_JUMP);
        assertEquals(Set.of(2), ends.get(ANCHOR)); assertEquals(Set.of(0), ends.get(NORTH));
        // The choice between the deck and what is beneath it is the climb mode, as for bridges.
        mek.setPosition(TOWER); mek.setElevation(4);
        MovePath roof = play.path(mek, 2, CLIMB_MODE_OFF, START_JUMP, FORWARDS);
        assertTrue(roof.isMoveLegal()); assertTrue(roof.getFinalElevation() <= 2, "Onto or into the base: " + roof.getFinalElevation());
        // Off the surface.
        mek.setPosition(EAST); mek.setElevation(8);
        MovePath off = play.path(mek, 2, CLIMB_MODE_ON, START_JUMP, FORWARDS);
        assertTrue(off.isMoveLegal()); assertEquals(0, off.getFinalElevation());
    }

    /** The surface is closed: who jumps along it stays on the side it came from, and changes it only where a hex of it is gone. */
    @Test void jumpsDontPassThroughTheSurface() {
        for (var climb : List.of(CLIMB_MODE_ON, CLIMB_MODE_OFF)) {
            for (boolean whole : new boolean[] { true, false }) {
                for (boolean over : new boolean[] { true, false }) {
                    var play = play();
                    if (!whole) { play.board.getHex(NORTH).removeBridge(); }
                    MovePath jump = play.path(play.mek(ANCHOR, over ? 5 : 2), 1, climb, START_JUMP, FORWARDS, TURN_RIGHT, FORWARDS);
                    assertTrue(jump.isMoveLegal()); assertEquals(EAST, jump.getFinalCoords());
                    var heights = jump.getStepVector().stream().filter(step -> step.getType() == FORWARDS).map(step -> step.getElevation()).toList();
                    assertEquals(whole ? over ? List.of(7, 8) : List.of(0, 0) : climb == CLIMB_MODE_ON ? List.of(0, 8) : List.of(0, 0), heights,
                          climb + ", from over it " + over + ", whole " + whole);
                }
            }
        }

        // The next hex of the surface is out of the jump's reach, or leaves no room beneath it: the jump ends before it.
        for (var hex : Map.of(7, 14, 0, 1).entrySet()) {
            var play = play(); play.board.getHex(EAST).addTerrain(new Terrain(Terrains.BRIDGE_ELEV, hex.getValue()));
            for (var climb : List.of(CLIMB_MODE_ON, CLIMB_MODE_OFF)) {
                assertFalse(play.path(play.mek(NORTH, hex.getKey()), 2, climb, START_JUMP, FORWARDS).isMoveLegal(), "Deck at " + hex.getValue());
            }
        }
    }

    @Test void deathFromAboveDoesntPassThroughTheSurface() {
        var play = play(); Player enemy = play.enemy();
        // Attacker, target, and whether it reaches the target: from outside it comes down on the surface.
        for (var attack : List.of(new Dive(OUTSIDE, 0, EAST, 0, false), new Dive(NORTH, 7, EAST, 0, false), new Dive(NORTH, 0, EAST, 8, false),
              new Dive(NORTH, 0, EAST, 0, true), new Dive(NORTH, 7, EAST, 8, true), new Dive(TOWER, 4, ANCHOR, 5, true))) {
            for (var climb : List.of(CLIMB_MODE_ON, CLIMB_MODE_OFF)) {
                var target = play.mek(attack.to(), attack.target()); target.setOwner(enemy); target.setDone(true);
                var attacker = play.mek(attack.from(), attack.start());
                MovePath path = play.path(attacker, attack.from().direction(attack.to()), climb, START_JUMP);
                path.addStep(DFA, target);
                var toHit = DfaAttackAction.toHit(play.game, attacker.getId(), target, path);
                assertEquals(attack.reaches(), toHit.getValue() != TargetRoll.IMPOSSIBLE, attack + ", " + climb + ": " + toHit.getDesc());
                play.game.removeEntity(target.getId(), 0); play.game.removeEntity(attacker.getId(), 0);
            }
        }
    }

    private record Dive(Coords from, int start, Coords to, int target, boolean reaches) { }

    /** A bridge whose end meets the surface is a structure of its own, and the option for bridges is not for the surface. */
    @Test void aBridgeBesideTheSurfaceStaysABridge() {
        Board flat = Board.createEmptyBoard(18, 18); Coords beside = NORTH.translated(0);
        var editor = SurfaceDemo.place(flat, ANCHOR);
        Hex hex = editor.board().getHex(beside);
        hex.addTerrain(new Terrain(Terrains.BRIDGE, 2, true, 0b001001));
        hex.addTerrain(new Terrain(Terrains.BRIDGE_ELEV, 7)); hex.addTerrain(new Terrain(Terrains.BRIDGE_CF, 40));
        Board board = SurfaceDemo.playable(editor.board());
        var bridge = board.getBridgeAt(beside); var surface = board.getBridgeAt(NORTH);
        assertEquals(List.of(beside), bridge.getCoordsList());
        assertEquals(Set.copyOf(SurfaceDemo.deck(ANCHOR)), Set.copyOf(surface.getCoordsList()));
        assertTrue(board.hasWalkableSurfaces());

        board.setBridgeCF(20);
        assertEquals(20, bridge.getCurrentCF(beside));
        for (Coords at : surface.getCoordsList()) { assertEquals(60, surface.getCurrentCF(at)); }
        assertEquals(board.getHex(ANCHOR).terrainLevel(Terrains.BLDG_CF), board.getBuildingAt(ANCHOR).getCurrentCF(ANCHOR));
    }

    @Test void theSurfaceIsNoPavement() {
        var play = play();
        assertFalse(play.board.getHex(EAST).hasPavementOrRoad()); assertFalse(play.board.getHex(ANCHOR).hasPavementOrRoad());
    }

    @Test void theEnvelopeOnTheSurfaceHasItsHeights() {
        var play = play(); var ends = envelope(play, play.mek(ANCHOR, 5), 8, CLIMB_MODE_ON);
        SurfaceDemo.deckHeights(ANCHOR).forEach((at, height) -> assertEquals(Set.of(height), ends.get(at), at.toString()));
        assertEquals(Set.of(4), ends.get(TOWER));
        assertNull(ends.get(OUTSIDE)); assertNull(ends.get(WEST));
        var below = envelope(play, play.mek(OUTSIDE, 0), 12, CLIMB_MODE_ON);
        for (Coords at : List.of(NORTH, SOUTH, EAST)) { assertEquals(Set.of(0), below.get(at), at.toString()); }
        assertEquals(Set.of(2), below.get(ANCHOR), "The base's roof");
    }

    @Test void theSurfaceCollapsesAsABridgeAndItsBuildingStays() {
        var play = play(); var deck = play.board.getBridgeAt(EAST);
        var high = play.mek(EAST, 8); var low = play.mek(ANCHOR, 5);
        fall(play, deck, EAST);
        assertEquals(0, high.getElevation()); assertEquals(5, low.getElevation());
        assertFalse(play.board.getHex(EAST).hasBridge()); assertNotNull(play.board.getHex(EAST).getRuin(Terrains.BRIDGE));
        assertEquals(Set.of(ANCHOR, NORTH, SOUTH), Set.copyOf(deck.getCoordsList().stream().filter(deck::hasCFIn).toList()));

        // Two of four: the rest stands. The third takes the last with it (TW p.62), the building stays.
        fall(play, deck, NORTH);
        assertTrue(play.board.getHex(ANCHOR).hasSurfaceDeck()); assertTrue(play.board.getHex(SOUTH).hasSurfaceDeck());
        fall(play, deck, SOUTH);
        assertFalse(play.board.getHex(ANCHOR).hasBridge());
        assertTrue(play.board.getHex(ANCHOR).containsTerrain(Terrains.BUILDING));
        assertEquals(2, low.getElevation(), "Onto the base's roof");
        assertNotNull(play.board.getBuildingAt(ANCHOR)); assertNull(play.board.getBridgeAt(ANCHOR));
    }

    @Test void aUnitBeneathAFallingSurfaceStaysWhereItIs() {
        var play = play(); var beneath = play.mek(EAST, 0);
        fall(play, play.board.getBridgeAt(EAST), EAST);
        assertEquals(EAST, beneath.getPosition()); assertEquals(0, beneath.getElevation());
    }

    @Test void theSurfaceFallsOnceMoreThanHalfOfItsBuildingIsGone() {
        Coords other = ANCHOR.translated(2, 6);
        var editor = SurfaceDemo.place(Board.createEmptyBoard(24, 24), ANCHOR);
        var play = new DeckGame(SurfaceDemo.playable(SurfaceDemo.place(editor.board(), other).board()));
        var above = play.mek(ANCHOR, 5); var roof = play.mek(ANCHOR, 2); var highest = play.mek(EAST, 8);
        fall(play, play.board.getBuildingAt(ANCHOR), ANCHOR);
        assertFalse(play.board.getHex(ANCHOR).containsTerrain(Terrains.BUILDING));
        assertTrue(play.board.getHex(ANCHOR).hasSurfaceDeck(), "One of two hexes stands");
        assertEquals(5, above.getElevation()); assertEquals(0, roof.getElevation());

        fall(play, play.board.getBuildingAt(TOWER), TOWER);
        for (Coords at : SurfaceDemo.deck(ANCHOR)) {
            assertFalse(play.board.getHex(at).hasBridge()); assertNotNull(play.board.getHex(at).getRuin(Terrains.BRIDGE));
        }
        assertNull(play.board.getBridgeAt(ANCHOR));
        assertEquals(0, above.getElevation()); assertEquals(0, highest.getElevation());
        assertEquals(SurfaceDemo.deckHeights(other), SurfaceDemo.decks(play.board), "Another placement's surface stays");
    }

    @Test void theShotThatFellsItsBuildingNamesTheSurface() {
        var play = play(); var shooter = play.mek(OUTSIDE, 0);
        assertEquals(Set.of(new HexStructure(ANCHOR, 0, false)), play.namedByShot(shooter, play.board.getBuildingAt(ANCHOR), ANCHOR),
              "The surface over it stands");
        var all = SurfaceDemo.deck(ANCHOR).stream().map(at -> new HexStructure(at, 0, true)).collect(Collectors.toSet());
        all.add(new HexStructure(TOWER, 0, false));
        assertEquals(all, play.namedByShot(shooter, play.board.getBuildingAt(TOWER), TOWER));
    }

    @Test void theBuildingUnderTheSurfaceOutlastsThePhaseThatEndsTheSurface() {
        var play = play(); var building = play.board.getBuildingAt(ANCHOR); int cf = building.getCurrentCF(ANCHOR);
        assertEquals(Set.of(new HexStructure(ANCHOR, 0, true)), play.namedByShot(play.mek(OUTSIDE, 0), play.board.getBridgeAt(ANCHOR), ANCHOR));
        play.manager.applyBuildingDamage();
        assertFalse(play.board.getHex(ANCHOR).hasBridge());
        assertTrue(play.board.getHex(ANCHOR).containsTerrain(Terrains.BUILDING));
        assertSame(building, play.board.getBuildingAt(ANCHOR)); assertEquals(cf, building.getCurrentCF(ANCHOR));
    }

    @Test void tooMuchWeightBringsTheSurfaceDownWhereItStands() {
        var play = play(); var deck = play.board.getBridgeAt(EAST);
        int cf = deck.getCurrentCF(EAST); assertEquals(60, cf);
        play.mek(EAST, 8);
        assertFalse(play.manager.checkForCollapse(deck, EAST, false, new Vector<>()));
        play.mek(EAST, 0); play.mek(EAST, 0);
        assertFalse(play.manager.checkForCollapse(deck, EAST, false, new Vector<>()), "Who is beneath doesn't weigh on it");
        play.mek(EAST, 8);
        assertTrue(play.manager.checkForCollapse(deck, EAST, false, new Vector<>()));
        assertEquals(3, play.board.getBridgeAt(ANCHOR).getCoordsList().stream().filter(deck::hasCFIn).count());
    }

    @Test void aFallFromTheRimPassesTheDecksAndALandingStopsOnThem() {
        var play = play(); var mek = play.mek(EAST, 8);
        play.manager.doEntityFallsInto(mek, 8, EAST, OUTSIDE, mek.getBasePilotingRoll(), true);
        assertEquals(OUTSIDE, mek.getPosition()); assertEquals(0, mek.getElevation());
        // One hex down the slope the deck catches it.
        mek = play.mek(EAST, 8);
        play.manager.doEntityFallsInto(mek, 8, EAST, NORTH, mek.getBasePilotingRoll(), true);
        assertEquals(7, mek.getElevation());
        var vtol = play.vtol(NORTH, 9);
        MovePath landing = play.path(vtol, 0, DOWN, DOWN);
        assertTrue(landing.isMoveLegal()); assertEquals(7, landing.getFinalElevation());
        assertFalse(play.path(vtol, 0, DOWN, DOWN, DOWN).isMoveLegal(), "The deck is the lowest it gets");
        vtol.setElevation(4);
        assertTrue(play.path(vtol, 0, DOWN, FORWARDS).isMoveLegal(), "Beneath it is air");
    }

    @Test void theBuildingAndTheSurfaceAreTargetsOfTheirOwn() {
        var play = play();
        var targets = BuildingTarget.allAt(ANCHOR, play.board, Targetable.TYPE_BUILDING);
        assertEquals(2, targets.size());
        assertEquals(List.of(0, 1), List.of(targets.get(0).getElevation(), targets.get(0).getHeight()));
        assertEquals(List.of(5, 0), List.of(targets.get(1).getElevation(), targets.get(1).getHeight()));
        assertTrue(targets.get(1).getDisplayName().contains("Upper Surface"), targets.get(1).getDisplayName());
        for (var target : targets) {
            var sent = play.game.getTarget(target.getTargetType(), target.getId());
            assertEquals(target.getId(), sent.getId()); assertEquals(ANCHOR, sent.getPosition()); assertEquals(target.getElevation(), sent.getElevation());
        }
        assertSame(play.board.getBuildingAt(ANCHOR), WallRules.getBuilding(play.game, targets.get(0)));
        assertSame(play.board.getBridgeAt(ANCHOR), WallRules.getBuilding(play.game, targets.get(1)));
        assertEquals(1, BuildingTarget.allAt(EAST, play.board, Targetable.TYPE_BUILDING).size());
        assertTrue(BuildingTarget.allAt(OUTSIDE, play.board, Targetable.TYPE_BUILDING).isEmpty());
    }

    private static void fall(DeckGame play, megamek.common.units.IBuilding structure, Coords at) {
        structure.setCurrentCF(0, at);
        play.manager.collapseBuilding(structure, play.game.getPositionMapMulti(), at, new Vector<>());
    }
}
