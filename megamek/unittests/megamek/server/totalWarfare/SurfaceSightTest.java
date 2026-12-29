/* Copyright (C) 2026 The MegaMek Team. SPDX-License-Identifier: GPL-3.0-or-later */
package megamek.server.totalWarfare;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;

import megamek.common.LosEffects;
import megamek.common.board.Coords;
import megamek.common.board.SurfaceDemo;
import megamek.common.equipment.EquipmentType;
import megamek.common.options.OptionsConstants;
import megamek.common.rolls.TargetRoll;
import megamek.common.units.BuildingTarget;
import megamek.common.units.Entity;
import megamek.common.units.Targetable;
import megamek.utils.BoardLoader;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The walkable surface of an authored building ({@link SurfaceDemo}) blocks the lines that pass through it, and only these. */
class SurfaceSightTest {
    private static final Coords ANCHOR = new Coords(8, 8);
    private static final Coords NORTH = SurfaceDemo.deck(ANCHOR).get(1), SOUTH = SurfaceDemo.deck(ANCHOR).get(2), EAST = SurfaceDemo.deck(ANCHOR).get(3);
    private DeckGame play;

    @BeforeAll static void equipment() { EquipmentType.initializeTypes(); }

    /** Decks 5, 7, 7 and 8 levels over ground of level 3. */
    @BeforeEach void play() { play = new DeckGame(SurfaceDemo.board(18, 18, 3, ANCHOR)); }

    /** Both ways, by the standard rules and by diagram. */
    private void sees(boolean clear, Entity one, Entity other) {
        for (boolean diagram : new boolean[] { false, true }) {
            play.game.getOptions().getOption(OptionsConstants.ADVANCED_COMBAT_TAC_OPS_LOS1).setValue(diagram);
            for (var pair : List.of(List.of(one, other), List.of(other, one))) {
                LosEffects los = LosEffects.calculateLOS(play.game, pair.get(0), pair.get(1));
                assertEquals(clear, los.canSee(), "diagram " + diagram + ", from " + pair.get(0).getPosition());
                var toHit = los.losModifiers(play.game);
                assertEquals(clear, toHit.getValue() != TargetRoll.IMPOSSIBLE);
                if (!clear) { assertEquals("LOS blocked by an upper surface.", toHit.getDesc()); }
            }
        }
    }

    @Test void whoIsOnItAndWhoIsBeneathItDontSeeEachOther() {
        var above = play.mek(EAST, 8); var beneath = play.mek(EAST, 0);
        sees(false, above, beneath);
        sees(false, play.infantry(EAST, 8), play.tank(EAST, 0));
        sees(false, play.mek(NORTH, 7), beneath);
        sees(false, above, play.mek(NORTH, 0));
        // Two hexes apart along the slope, and across it, between the hexes beside the line.
        sees(false, play.mek(NORTH, 7), play.mek(EAST.translated(2), 0));
        sees(false, play.mek(ANCHOR, 5), beneath);
    }

    @Test void linesWhollyOverItOrWhollyBeneathItAreFree() {
        sees(true, play.mek(NORTH, 7), play.mek(EAST, 8));
        sees(true, play.mek(ANCHOR, 5), play.mek(EAST, 8));
        sees(true, play.mek(NORTH, 0), play.mek(EAST, 0));
        sees(true, play.mek(NORTH.translated(0, 2), 0), play.mek(SOUTH.translated(3, 2), 0));
        sees(true, play.vtol(NORTH.translated(0, 2), 9), play.vtol(SOUTH.translated(3, 2), 9));
        sees(true, play.vtol(NORTH, 9), play.vtol(NORTH, 10));
    }

    @Test void aUnitSeesOverTheRimOfItsOwnHex() {
        Coords beside = EAST.translated(2);
        sees(true, play.mek(EAST, 8), play.mek(beside, 0));
        sees(true, play.mek(EAST, 8), play.tank(EAST.translated(2, 4), 0));
        sees(true, play.mek(EAST, 0), play.mek(beside, 0));
        // One hex behind the rim the surface is in the way.
        sees(false, play.mek(NORTH, 7), play.mek(EAST.translated(2, 3), 0));
    }

    @Test void aSlopeHidesWhoIsLowerThanItsNextStep() {
        // A tank's height on the 7 is the level of the 8: as behind a hill, it doesn't look over the step.
        sees(false, play.tank(NORTH, 7), play.vtol(EAST.translated(2, 2), 7));
        sees(true, play.mek(NORTH, 7), play.vtol(EAST.translated(2, 2), 8));
        sees(false, play.tank(ANCHOR, 5), play.tank(EAST, 8));
    }

    @Test void theRulerNamesTheHexWhereTheLineIsClosed() {
        var flyer = play.vtol(NORTH.translated(0), 12); var ground = play.mek(SOUTH.translated(3, 2), 0);
        sees(false, flyer, ground);
        var info = LosEffects.prepLosAttackInfo(play.game, flyer, ground, flyer.getPosition(), ground.getPosition(), 0, false, true);
        info.attackAbsHeight = 15; info.targetAbsHeight = 4;
        assertEquals(SOUTH, LosEffects.calculateLos(play.game, info, true).getBlockingHex());
    }

    @Test void alongAHexsideEitherSideClosesTheLineAndAFallenHexIsOpen() {
        var flyer = play.vtol(ANCHOR, 12); var ground = play.mek(EAST, 0);
        fall(EAST);
        sees(false, flyer, ground);
        fall(SOUTH);
        assertTrue(play.board.getHex(NORTH).hasSurfaceDeck());
        sees(false, flyer, ground);
        play.board.getHex(NORTH).removeBridge();
        sees(true, flyer, ground);
    }

    /** From beneath a unit aims at its lower side, from above at its upper one. */
    @Test void theSurfaceItselfIsATargetFromEitherSide() {
        Coords beside = EAST.translated(2);
        for (Entity unit : List.of(play.mek(EAST, 0), play.tank(EAST, 0), play.mek(NORTH, 0), play.mek(beside, 0), play.mek(beside.translated(2, 3), 0),
              play.mek(NORTH, 7), play.mek(EAST, 8), play.vtol(beside.translated(2), 12), play.vtol(NORTH, 12), play.vtol(NORTH, 4))) {
            aims(true, unit, EAST);
        }
        aims(true, play.mek(ANCHOR, 2), ANCHOR);
        aims(true, play.mek(ANCHOR, 0), ANCHOR);
        aims(true, play.tank(ANCHOR.translated(5), 4), ANCHOR);
        // Low over the deck's near side, the slope between them hides the far one; high up, the deck between hides what is beneath it.
        aims(false, play.tank(ANCHOR.translated(5), 4), EAST);
        sees(false, play.vtol(NORTH, 12), play.mek(SOUTH, 0));
    }

    private void aims(boolean clear, Entity unit, Coords at) {
        var surface = BuildingTarget.allAt(at, play.board, Targetable.TYPE_BUILDING).getLast();
        for (boolean diagram : new boolean[] { false, true }) {
            play.game.getOptions().getOption(OptionsConstants.ADVANCED_COMBAT_TAC_OPS_LOS1).setValue(diagram);
            assertEquals(clear, LosEffects.calculateLOS(play.game, unit, surface).canSee(),
                  "diagram " + diagram + ", from " + unit.getPosition() + " elevation " + unit.getElevation());
        }
    }

    /** TW "Effects of Intervening Terrain": bridges don't block. */
    @Test void aBridgeOfTheSameHeightBlocksNothing() {
        StringBuilder text = new StringBuilder("size 3 5\n");
        for (int y = 1; y <= 5; y++) {
            for (int x = 1; x <= 3; x++) {
                text.append("hex %02d%02d 3 \"%s\" \"\"\n".formatted(x, y, x != 2 ? "" : switch (y) {
                    case 2 -> "bridge:2:8;bridge_elev:7;bridge_cf:60";
                    case 3 -> "bridge:2:9;bridge_elev:8;bridge_cf:60";
                    case 4 -> "bridge:2:1;bridge_elev:7;bridge_cf:60";
                    default -> "";
                }));
            }
        }
        play = new DeckGame(BoardLoader.initializeBoard(text.append("end\n").toString()));
        Coords middle = new Coords(1, 2);
        sees(true, play.mek(middle, 8), play.mek(middle, 0));
        sees(true, play.mek(middle, 8), play.mek(middle.translated(0), 0));
        sees(true, play.mek(middle.translated(0), 7), play.mek(middle.translated(3), 0));
    }

    private void fall(Coords at) {
        var deck = play.board.getBridgeAt(at);
        deck.setCurrentCF(0, at);
        play.manager.collapseBuilding(deck, play.game.getPositionMapMulti(), at, new java.util.Vector<>());
    }
}
