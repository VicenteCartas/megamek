/* Copyright (C) 2026 The MegaMek Team. SPDX-License-Identifier: GPL-3.0-or-later */
package megamek.client.ui.boardeditor;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import megamek.client.ui.boardeditor.BoardEditorSession.Action;
import megamek.client.ui.boardeditor.BoardEditorSession.Command;
import megamek.common.Configuration;
import megamek.common.Hex;
import megamek.common.board.Board;
import megamek.common.board.BoardFile;
import megamek.common.board.BuildingVolumes;
import megamek.common.board.Coords;
import megamek.common.board.HexAppearance;
import megamek.common.board.SurfaceDemo;
import megamek.common.loaders.MapSettings;
import megamek.common.units.IBuilding;
import megamek.common.units.Terrain;
import megamek.common.units.Terrains;
import megamek.common.util.BoardUtilities;
import megamek.utilities.BuildingBaker;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The board editor bakes an authored building's walkable surfaces into its hexes ({@link BuildingVolumes#decks}). */
class BoardEditorSurfaceTest {
    private static final Coords ANCHOR = new Coords(8, 8), TOWER = SurfaceDemo.tower(ANCHOR);

    @Test void placingMovingAndDeletingBakeTheDeckOverItsBuildingAndOverOpenGround(@TempDir Path dir) throws Exception {
        var editor = SurfaceDemo.place(Board.createEmptyBoard(18, 18), ANCHOR);
        assertBaked(editor.board(), ANCHOR);
        assertTrue(editor.snapshot().issues().stream().noneMatch(issue -> SurfaceDemo.deck(ANCHOR).contains(issue.coords())), editor.snapshot().issues().toString());

        var file = dir.resolve("deck.board2"); editor.save(file);
        assertBaked(BoardFile.read(file), ANCHOR);
        assertEquals(tokens(editor.board()), tokens(BoardFile.read(file)));

        // A model moved one column east leaves nothing behind.
        Coords moved = ANCHOR.translated(1).translated(2);
        String id = editor.board().getHex(ANCHOR).getBuildingReference().id();
        editor.command(new Command(Action.SELECT_AT, ANCHOR.getX() + "," + ANCHOR.getY(), ""), null);
        editor.command(new Command(Action.SELECT_OBJECT, id), null);
        editor.command(new Command(Action.OBJECT_VALUE, "x", "1.5"), null);
        assertBaked(editor.board(), moved);
        for (Coords left : List.of(ANCHOR, TOWER)) { assertTrue(editor.board().getHex(left).getBuildingReference() == null); }
        editor.command(new Command(Action.UNDO), null);
        assertBaked(editor.board(), ANCHOR);
        editor.command(new Command(Action.REDO), null);
        assertBaked(editor.board(), moved);
        editor.command(new Command(Action.UNDO), null);

        editor.command(new Command(Action.SELECT_AT, ANCHOR.getX() + "," + ANCHOR.getY(), ""), null);
        editor.command(new Command(Action.SELECT_OBJECT, id), null);
        editor.command(new Command(Action.DELETE_SELECTION), null);
        assertEquals(tokens(Board.createEmptyBoard(18, 18)), tokens(editor.board()));
        editor.command(new Command(Action.UNDO), null);
        assertBaked(editor.board(), ANCHOR);
        assertEquals(0, editor.bakeBuildings(), "Baking the same model again changes nothing");
        assertBaked(editor.board(), ANCHOR);
    }

    @Test void theDeckFollowsTheGroundAndNoRoadBridgeOrBuildingTakesItsHex() {
        var editor = SurfaceDemo.place(Board.createEmptyBoard(18, 18), ANCHOR);
        Coords east = SurfaceDemo.deck(ANCHOR).get(3);
        select(editor, east);
        editor.command(new Command(Action.ELEVATION, "2"), null);
        assertEquals(6, SurfaceDemo.decks(editor.board()).get(east), "The surface stays; its height counts from the hex's ground");
        editor.command(new Command(Action.UNDO), null);

        String before = tokens(editor.board());
        editor.command(new Command(Action.ADD_COMPONENT, "building"), null);
        editor.command(new Command(Action.TERRAIN, "bridge_elev", "3"), null);
        editor.command(new Command(Action.BRIDGE_TYPE, "natural"), null);
        editor.command(new Command(Action.PILLARS, "true"), null);
        assertEquals(before, tokens(editor.board()));

        // A copy of a hex has no share of the model.
        editor.command(new Command(Action.COPY), null);
        select(editor, new Coords(1, 1));
        editor.command(new Command(Action.PASTE), null);
        assertEquals(before, tokens(editor.board()));

        // Taking the deck away takes the building with it, as removing any of its hexes does.
        select(editor, east);
        editor.command(new Command(Action.REMOVE_COMPONENT, "bridge"), null);
        assertEquals(tokens(Board.createEmptyBoard(18, 18)), tokens(editor.board()));
    }

    @Test void otherStructuresKeepTheirHexesUnderTheOverhang() {
        Coords house = SurfaceDemo.deck(ANCHOR).get(1), bridge = SurfaceDemo.deck(ANCHOR).get(2);
        Board board = Board.createEmptyBoard(18, 18);
        for (var terrain : new Hex(0, "building:1:0;bldg_cf:15;bldg_elev:2", null).getTerrainTypes()) {
            board.getHex(house).addTerrain(new Hex(0, "building:1:0;bldg_cf:15;bldg_elev:2", null).getTerrain(terrain));
        }
        for (var terrain : new Hex(0, "bridge:1:9;bridge_cf:15;bridge_elev:1", null).getTerrainTypes()) {
            board.getHex(bridge).addTerrain(new Hex(0, "bridge:1:9;bridge_cf:15;bridge_elev:1", null).getTerrain(terrain));
        }
        var editor = SurfaceDemo.place(board, ANCHOR);
        assertEquals(Set.of(ANCHOR, SurfaceDemo.deck(ANCHOR).get(3)), SurfaceDemo.decks(editor.board()).keySet());
        for (Coords kept : List.of(house, bridge)) { assertNull(editor.board().getHex(kept).getBuildingReference()); }
        assertEquals(1, editor.board().getHex(bridge).terrainLevel(Terrains.BRIDGE_ELEV));
        assertEquals(2, editor.board().getHex(house).terrainLevel(Terrains.BLDG_ELEV));
    }

    @Test void aCollapsedDeckStaysDownUnderCosmeticEditsAndRisesWithNothingElse() {
        var editor = SurfaceDemo.place(Board.createEmptyBoard(18, 18), ANCHOR);
        Coords east = SurfaceDemo.deck(ANCHOR).get(3);
        String id = editor.board().getHex(ANCHOR).getBuildingReference().id();
        for (Coords at : List.of(east, ANCHOR)) {
            Hex fallen = editor.board().getHex(at).duplicate(); fallen.ruinStructure(true); editor.board().setHex(at, fallen);
        }
        select(editor, ANCHOR);
        editor.command(new Command(Action.SELECT_OBJECT, id), null);
        editor.command(new Command(Action.OBJECT_VALUE, "name", "Relay"), null);
        assertEquals(Set.of(SurfaceDemo.deck(ANCHOR).get(1), SurfaceDemo.deck(ANCHOR).get(2)), SurfaceDemo.decks(editor.board()).keySet());
        editor.bakeBuildings();
        assertEquals(Set.of(SurfaceDemo.deck(ANCHOR).get(1), SurfaceDemo.deck(ANCHOR).get(2)), SurfaceDemo.decks(editor.board()).keySet());
        assertTrue(editor.board().getHex(ANCHOR).containsTerrain(Terrains.BUILDING), "Its building stands");
        assertEquals(id, editor.board().getHex(east).getBuildingReference().id());
    }

    @Test void flipsAndCropsKeepTheDeckAndItsReference() {
        Board board = SurfaceDemo.place(Board.createEmptyBoard(18, 18), ANCHOR).board();
        Board flipped = BoardUtilities.resize(board, 0, 0, 0, 0);
        BoardUtilities.flip(flipped, true, true); BoardUtilities.flip(flipped, true, true);
        assertEquals(tokens(board), tokens(flipped));
        BoardUtilities.flip(flipped, true, true);
        var expected = new HashMap<Coords, Integer>();
        SurfaceDemo.deckHeights(ANCHOR).forEach((at, height) -> expected.put(new Coords(17 - at.getX(), 17 - at.getY()), height));
        assertEquals(expected, SurfaceDemo.decks(flipped));

        Board cropped = BoardUtilities.resize(board, 0, 0, 0, -9);
        Coords east = new Coords(1, 8);
        assertEquals(Map.of(east, 8, east.translated(4), 7, east.translated(5), 7), SurfaceDemo.decks(cropped));
    }

    @Test void fourSheetsWithAPartEachJoinIntoTheWholeBuilding(@TempDir Path dir) throws Exception {
        Coords anchor = new Coords(14, 17);
        Board whole = SurfaceDemo.place(Board.createEmptyBoard(32, 34), anchor).board();
        Board[] sheets = new Board[4];
        for (int i = 0; i < 4; i++) {
            int x = i % 2, y = i / 2;
            Board sheet = BoardUtilities.resize(whole, -17 * y, -16 * (1 - x), -17 * (1 - y), -16 * x);
            // Each sheet is a document of its own: its own placement of the whole model, baked on this sheet alone.
            Path file = dir.resolve("sheet" + i + ".board2"); BoardFile.save(sheet, file);
            String cut = tokens(sheet);
            BuildingBaker.main(new String[] { file.toString() });
            sheets[i] = BoardFile.read(file);
            assertEquals(cut, tokens(sheets[i]), "A sheet bakes to the same hexes, heights and outer connections, sheet " + i);
        }
        assertEquals(4, java.util.Arrays.stream(sheets).mapToInt(sheet -> SurfaceDemo.decks(sheet).size()).sum());
        assertTrue(java.util.Arrays.stream(sheets).filter(sheet -> !SurfaceDemo.decks(sheet).isEmpty()).count() > 2, "The deck lies on three sheets");

        for (boolean turned : new boolean[] { false, true }) {
            // The same four sheets, or all of them upside down and the other way round.
            Board[] parts = new Board[4];
            for (int i = 0; i < 4; i++) {
                Board part = BoardUtilities.resize(sheets[i], 0, 0, 0, 0);
                if (turned) { BoardUtilities.flip(part, true, true); }
                parts[turned ? 3 - i : i] = part;
            }
            Board joined = BoardUtilities.combine(16, 17, 2, 2, parts, MapSettings.MEDIUM_GROUND, 1);
            if (turned) { BoardUtilities.flip(joined, true, true); }
            assertEquals(tokens(whole), tokens(joined));
            Board game = SurfaceDemo.playable(joined);
            var deck = game.getBridgeAt(anchor);
            assertEquals(Set.copyOf(SurfaceDemo.deck(anchor)), Set.copyOf(deck.getCoordsList()), "One deck from four placements");
            assertEquals(IBuilding.BRIDGE, deck.getBldgClass());
            assertEquals(Set.of(anchor, SurfaceDemo.tower(anchor)), Set.copyOf(game.getBuildingAt(anchor).getCoordsList()));
        }

        // One sheet alone: the deck ends at its edge.
        for (Board sheet : sheets) {
            Board game = SurfaceDemo.playable(sheet);
            for (Coords at : SurfaceDemo.decks(game).keySet()) {
                for (int side = 0; side < 6; side++) {
                    assertTrue(!game.getHex(at).containsTerrainExit(Terrains.BRIDGE, side) || game.contains(at.translated(side)));
                }
                assertNotNull(game.getBridgeAt(at));
            }
        }
    }

    /** The one test on a real building: its boards hold what its model says, so baking them again changes nothing. */
    @Test void theInstalledHpgBoardsMatchTheirModel() throws Exception {
        try (var files = Files.list(Configuration.boardsDir().toPath().resolve("Map Pack City/HPG Complex"))) {
            var boards = files.filter(file -> file.toString().endsWith(".board2")).toList();
            assertFalse(boards.isEmpty());
            for (Path file : boards) {
                var editor = new BoardEditorSession();
                editor.open(file);
                assertEquals(0, editor.bakeBuildings(), "Run BuildingBaker on " + file.getFileName());
            }
        }
        // The four sheets that hold a part of it each make the same dish as the complete map, and it is one structure.
        Path folder = Configuration.boardsDir().toPath().resolve("Map Pack City/HPG Complex");
        Board[] sheets = new Board[4]; String[] names = { "HPG Offices", "HPG Heliport", "Family Quarters", "HPG Engineering" };
        for (int i = 0; i < 4; i++) { sheets[i] = BoardFile.read(folder.resolve("16x17 " + names[i] + " (Real HPG).board2")); }
        Board joined = SurfaceDemo.playable(BoardUtilities.combine(16, 17, 2, 2, sheets, MapSettings.MEDIUM_GROUND, 1));
        Board complete = BoardUtilities.resize(BoardFile.read(folder.resolve("48x34 HPG Complex.board2")), 0, 0, 0, -16);
        var dish = SurfaceDemo.decks(joined);
        assertEquals(SurfaceDemo.decks(complete), dish);
        for (Coords at : dish.keySet()) {
            assertEquals(dish.keySet(), Set.copyOf(joined.getBridgeAt(at).getCoordsList()));
        }
    }

    @Test void deckAndBuildingAreTwoStructuresOfTheGame() {
        Board board = SurfaceDemo.board(18, 18, 3, ANCHOR);
        var building = board.getBuildingAt(ANCHOR); var deck = board.getBridgeAt(ANCHOR);
        assertNotEquals(building, deck); assertNotEquals(building.getId(), deck.getId());
        assertEquals(Set.of(ANCHOR, TOWER), Set.copyOf(building.getCoordsList()));
        assertEquals(Set.copyOf(SurfaceDemo.deck(ANCHOR)), Set.copyOf(deck.getCoordsList()));
        assertEquals(2, building.getHeight(ANCHOR));
        assertTrue(deck.toString().matches("\\w+ Upper Surface #\\d+"), deck.toString());
        assertEquals(0, deck.getArmor(ANCHOR));
        assertSame(building, board.getStructureUnder(ANCHOR, 2)); assertSame(deck, board.getStructureUnder(ANCHOR, 5));
        assertNull(board.getBridgeAt(TOWER));
    }

    /** The whole building at the anchor and nothing else: heights, construction, references and connections. */
    private static void assertBaked(Board board, Coords anchor) {
        assertEquals(SurfaceDemo.deckHeights(anchor), SurfaceDemo.decks(board));
        var deck = new HashSet<>(SurfaceDemo.deck(anchor)); var members = new HashSet<>(deck); members.add(SurfaceDemo.tower(anchor));
        String id = null;
        for (int x = 0; x < board.getWidth(); x++) {
            for (int y = 0; y < board.getHeight(); y++) {
                Coords at = new Coords(x, y); Hex hex = board.getHex(at);
                assertEquals(members.contains(at), hex.getBuildingReference() != null, at.toString());
                assertEquals(at.equals(anchor) || at.equals(SurfaceDemo.tower(anchor)), hex.containsTerrain(Terrains.BUILDING), at.toString());
                assertTrue(hex.isValid(null), at.toString());
                if (!deck.contains(at)) { continue; }
                if (id == null) { id = hex.getBuildingReference().id(); }
                assertEquals(id, hex.getBuildingReference().id());
                assertEquals(HexAppearance.SURFACE_DECK, hex.getAppearance().get("bridge"));
                Hex construction = board.getHex(anchor);
                assertEquals(construction.terrainLevel(Terrains.BUILDING), hex.terrainLevel(Terrains.BRIDGE));
                assertEquals(construction.terrainLevel(Terrains.BLDG_CF), hex.terrainLevel(Terrains.BRIDGE_CF));
                for (int side = 0; side < 6; side++) {
                    assertEquals(deck.contains(at.translated(side)), hex.containsTerrainExit(Terrains.BRIDGE, side), at + " side " + side);
                }
            }
        }
    }

    /** Every hex's level, terrain with its connections, ruin and look; and whether an authored building owns it. */
    private static String tokens(Board board) {
        var result = new StringBuilder();
        for (int x = 0; x < board.getWidth(); x++) {
            for (int y = 0; y < board.getHeight(); y++) {
                Hex hex = board.getHex(x, y);
                var terrains = new LinkedHashMap<Integer, String>();
                java.util.Arrays.stream(hex.getTerrainTypes()).sorted().filter(type -> !Terrains.AUTOMATIC.contains(type))
                      .forEach(type -> terrains.put(type, hex.getTerrain(type).toBoardString()));
                if (hex.getLevel() == 0 && terrains.isEmpty() && hex.getBuildingReference() == null) { continue; }
                result.append(x).append(',').append(y).append(' ').append(hex.getLevel()).append(' ').append(terrains.values())
                      .append(hex.getAppearance()).append(hex.getBuildingReference() != null).append('\n');
            }
        }
        return result.toString();
    }

    private static void select(BoardEditorSession editor, Coords at) {
        editor.command(new Command(Action.SELECT_AT, at.getX() + "," + at.getY(), ""), null);
    }
}
