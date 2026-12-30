/* Copyright (C) 2026 The MegaMek Team. SPDX-License-Identifier: GPL-3.0-or-later */
package megamek.client.bot.princess;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import megamek.common.Player;
import megamek.common.board.Board;
import megamek.common.board.Coords;
import megamek.common.enums.GamePhase;
import megamek.common.equipment.EquipmentType;
import megamek.common.game.Game;
import megamek.common.game.GameTurn;
import megamek.common.loaders.MekFileParser;
import megamek.common.moves.MovePath;
import megamek.common.units.Entity;
import megamek.utils.BoardLoader;
import org.apache.logging.log4j.Level;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** Where a bot puts a unit whose whole zone lies under a deck: its hexes have two heights, the ground and the deck. */
class DeploymentPlaceTest {
    private static final int STRONG = 200;
    private static final String JUMPER = "Wolverine WVR-6R.mtf", WALKER = "Crab CRB-30.mtf";
    /** The bot's zone, which the deck covers: columns and rows FROM to TO. */
    private static final int FROM = 4, TO = 6;

    private final Princess princess = new Princess("North", "localhost", 0) {
        @Override
        public void deploy(int id, Coords coords, int boardId, int facing, int elevation, List<Entity> loaded, boolean drop) {
            place = coords;
            height = elevation;
        }

        @Override
        public void sendDeleteEntity(int id) {
            removed = true;
        }

        @Override
        public void sendChat(String message, Level level) { }

        @Override
        Entity getEntityToDeploy(GameTurn turn) {
            return next;
        }

        @Override
        Precognition getPrecognition() {
            return walksOn == null ? super.getPrecognition() : walksOn;
        }

        @Override
        protected double rankKernelAroundCoords(MovePath start, Entity unit, int radius, BasicPathRanker ranker) {
            ranked.add(start.getFinalCoords() + " at " + unit.getElevation());
            return super.rankKernelAroundCoords(start, unit, radius, ranker);
        }
    };
    /** The places the bot has ranked. */
    private final List<String> ranked = new ArrayList<>();
    private final Game game = princess.getGame();
    private Entity next;
    /** Knows no path: a unit walks on at the place it was given. */
    private Precognition walksOn;
    private Coords place;
    private int height;
    private boolean removed;
    private int ids;
    private int deck = 7;
    /** The level of the hexes around the zone. */
    private int around;

    @BeforeAll
    static void initializeEquipment() {
        EquipmentType.initializeTypes();
    }

    @AfterEach
    void stop() {
        princess.die();
    }

    private Board board(String beneath, int strength) {
        StringBuilder data = new StringBuilder("size 11 11\n");
        for (int y = 0; y < 11; y++) {
            for (int x = 0; x < 11; x++) {
                String terrain = isZone(x, y) ? "%sbridge:1:63;bridge_elev:%d;bridge_cf:%d".formatted(beneath, deck, strength) : "";
                data.append("hex %02d%02d %d \"%s\" \"\"\n".formatted(x + 1, y + 1, isZone(x, y) ? 0 : around, terrain));
            }
        }
        return BoardLoader.initializeBoard(data + "end");
    }

    private static boolean isZone(int x, int y) {
        return (x >= FROM) && (x <= TO) && (y >= FROM) && (y <= TO);
    }

    private void play(String beneath, int strength) {
        game.setBoard(board(beneath, strength));
        Player bot = new Player(0, "North");
        bot.setTeam(1);
        game.addPlayer(0, bot);
        princess.setLocalPlayerNumber(0);
        game.setPhase(GamePhase.DEPLOYMENT);
        princess.initialize();
    }

    private Entity unit(String file) {
        Entity unit = assertDoesNotThrow(() -> new MekFileParser(new File("testresources/data/mekfiles/" + file)).getEntity());
        unit.setId(ids++);
        unit.setGame(game);
        unit.setOwner(game.getPlayer(0));
        unit.setStartingPos(Board.START_ANY);
        unit.setStartingAnyNWx(FROM);
        unit.setStartingAnyNWy(FROM);
        unit.setStartingAnySEx(TO);
        unit.setStartingAnySEy(TO);
        game.addEntity(unit);
        return unit;
    }

    /** A unit of the bot that stands in the hex already. */
    private void standing(String file, Coords hex, int elevation) {
        Entity unit = unit(file);
        unit.setPosition(hex);
        unit.setElevation(elevation);
        unit.setDeployed(true);
        unit.setDone(true);
    }

    private void deploys(String file) {
        next = unit(file);
        princess.calculateDeployment();
        assertTrue(removed || isZone(place.getX(), place.getY()), "in its zone");
    }

    @Test
    void theDeckTakesAUnitWhereNothingElseDoes() {
        // too low for a Mek to stand beneath
        deck = 1;
        play("", STRONG);
        deploys(WALKER);
        assertEquals(deck, height);
        assertFalse(removed);
        // and too high above everything around it for one that cannot jump
        around = -5;
        play("", STRONG);
        deploys(JUMPER);
        assertEquals(deck, height);
        assertFalse(removed);
        deploys(WALKER);
        assertTrue(removed);
    }

    @Test
    void theGroundIsPreferredWhereItIsAsGood() {
        play("", STRONG);
        deploys(JUMPER);
        assertEquals(0, height);
    }

    @Test
    void eachPlaceIsRankedOnce() {
        play("", STRONG);
        List<Coords> zone = new ArrayList<>();
        for (int x = FROM; x <= TO; x++) {
            for (int y = FROM; y <= TO; y++) { zone.add(new Coords(x, y)); }
        }
        assertTrue(zone.contains(princess.rankDeploymentCoords(unit(JUMPER), zone)));
        assertEquals(2 * zone.size(), ranked.size());
        assertEquals(ranked.size(), Set.copyOf(ranked).size());
    }

    @Test
    void theDeckIsPreferredOverHazardousGroundByAUnitThatCanLeaveIt() {
        play("swamp:1;", STRONG);
        deploys(JUMPER);
        assertEquals(deck, height);
        deploys(WALKER);
        assertEquals(0, height);
    }

    @Test
    void theDeckCarriesNoMoreThanItsStrengthWithAllWhoStandOnIt() {
        play("swamp:1;", 40);
        deploys(JUMPER);
        assertEquals(0, height, "55 tons on 40");
        play("swamp:1;", 59);
        deploys(JUMPER);
        assertEquals(deck, height, "55 tons on 59");
        for (int x = FROM; x <= TO; x++) {
            for (int y = FROM; y <= TO; y++) { standing("Elemental Battle Armor [Laser](Sqd5).blk", new Coords(x, y), deck); }
        }
        deploys(JUMPER);
        assertEquals(0, height, "with who stands on it already");
    }

    @Test
    void aFullDeckTakesNoMore() {
        play("swamp:1;", STRONG);
        for (int x = FROM; x <= TO; x++) {
            for (int y = FROM; y <= TO; y++) { if ((x != FROM) || (y != FROM)) { standing(JUMPER, new Coords(x, y), deck); } }
        }
        deploys(JUMPER);
        assertEquals(deck, height);
        assertEquals(new Coords(FROM, FROM), place, "the last free place");
        standing(JUMPER, place, deck);
        deploys(JUMPER);
        assertEquals(0, height, "beneath those on the deck");
    }

    @Test
    void aUnitThatWalksOnStartsAtTheHeightItsHexWasChosenFor() {
        play("swamp:1;", STRONG);
        Entity unit = unit(JUMPER);
        walksOn = mock(Precognition.class, RETURNS_DEEP_STUBS);
        princess.calculateDeploymentPathForMovementPhase(unit);
        assertEquals(deck, unit.getElevation());
    }
}
