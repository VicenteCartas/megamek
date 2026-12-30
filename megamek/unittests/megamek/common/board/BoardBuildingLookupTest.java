/* Copyright (C) 2026 The MegaMek Team. SPDX-License-Identifier: GPL-3.0-or-later */
package megamek.common.board;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Vector;

import megamek.common.Configuration;
import megamek.common.enums.BuildingType;
import megamek.common.equipment.EquipmentType;
import megamek.common.loaders.MapSettings;
import megamek.common.units.BuildingTerrain;
import megamek.common.units.IBuilding;
import megamek.common.units.MobileStructure;
import megamek.common.util.BoardUtilities;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** The buildings in a hex, which the board looks up by hex, against a search through all of its buildings. */
class BoardBuildingLookupTest {

    @BeforeAll static void equipment() { EquipmentType.initializeTypes(); }

    @Test void onACity() {
        var sheets = new Board[9];
        var names = List.of("Downtown", "Residential", "Suburbs", "Residential", "Downtown", "Skyscraper", "Suburbs", "Residential", "Downtown");
        for (int i = 0; i < 9; i++) {
            sheets[i] = new Board();
            sheets[i].load(sheet(names.get(i)));
        }
        var board = BoardUtilities.combine(16, 17, 3, 3, sheets, MapSettings.MEDIUM_GROUND);
        followsEveryChange(board);
        board.load(sheet("Skyscraper"));
        check(board, "Another map in its place");
    }

    private static File sheet(String name) { return new File(Configuration.boardsDir(), "Map Set 6/16x17 City (" + name + ").board"); }

    @Test void onTheHpg() throws Exception {
        var board = SurfaceDemo.playable(BoardFile.read(Configuration.boardsDir().toPath()
              .resolve("Map Pack City/HPG Complex/48x34 HPG Complex.board2")));
        // The dish over its building, whichever falls first.
        for (boolean dish : new boolean[] { true, false }) {
            var copy = serialized(board);
            Coords both = hexes(copy).stream().filter(at -> copy.getBuildingsAt(at).size() > 1).findFirst().orElseThrow();
            copy.collapseBuilding(dish ? copy.getBridgeAt(both) : copy.getBuildingAt(both), both);
            assertEquals(dish, copy.getBridgeAt(both) == null);
            assertEquals(1, copy.getBuildingsAt(both).size());
            check(copy, "One of two in a hex");
        }
        followsEveryChange(board);
    }

    private static void followsEveryChange(Board board) {
        check(board, "Load");
        check(BoardUtilities.resize(board, 0, 0, 0, 0), "Copy");
        Board other = serialized(board);
        check(other, "Serialization");

        // Its largest buildings fall: a hex, hex by hex as a client is told, at once; and one is taken away.
        var buildings = Collections.list(board.getBuildings()).stream()
              .sorted(Comparator.comparingInt((IBuilding building) -> building.getCoordsList().size()).reversed()).toList();
        IBuilding first = buildings.get(0), second = buildings.get(1), third = buildings.get(2), fourth = buildings.get(3);
        Coords hex = first.getCoordsList().getFirst();
        board.collapseBuilding(first, hex);
        assertFalse(board.getBuildingsAt(hex).contains(first));
        check(board, "Collapse of a hex");
        check(serialized(board), "Serialization of a damaged building");
        board.collapseBuilding(new Vector<>(second.getCoordsList()), second.getId());
        check(board, "Collapse hex by hex");
        board.collapseBuilding(third);
        check(board, "Collapse of a building");
        var ground = fourth.getCoordsList();
        board.removeBuilding(fourth);
        check(board, "Removal");
        check(other, "Another copy of the board");

        // An update puts another object in the building's place.
        IBuilding update = theSame(first, other);
        board.addBuildingToBoard(update);
        assertTrue(board.getBuildingsAt(hex).stream().anyMatch(building -> building == update));
        check(board, "Update");

        // A structure that moves tells the board nothing. A building of the map can come after it in the list.
        var mobile = new MobileStructure(BuildingType.HARDENED, IBuilding.FORTRESS);
        mobile.configureConstruction(BuildingType.HARDENED, IBuilding.FORTRESS, 4, 150, 0,
              List.of(new CubeCoords(-1, 0, 1), CubeCoords.ZERO, new CubeCoords(1, 0, -1)));
        mobile.setId(5_000_000);
        mobile.setPosition(ground.getFirst());
        board.addBuildingToBoard(mobile);
        check(board, "Moving structure");
        board.addBuildingToBoard(fourth);
        assertEquals(List.of(mobile, fourth), board.getBuildingsAt(ground.getFirst()));
        check(board, "A building added after it");
        for (int side = 0; side < 6; side++) {
            mobile.setPosition(mobile.getPosition().translated(side, 3));
            mobile.setFacing(side);
            assertSame(mobile, board.getBuildingsAt(mobile.getPosition()).stream()
                  .filter(MobileStructure.class::isInstance).findFirst().orElse(null));
            check(board, "Its move");
        }
        Coords part = mobile.getCoordsList().getFirst();
        board.collapseBuilding(mobile, part);
        assertFalse(board.getBuildingsAt(part).contains(mobile));
        check(board, "Collapse of a hex of it");
        other = serialized(board);
        check(other, "Serialization with it");
        board.addBuildingToBoard(theSame(mobile, other));
        check(board, "Its update");
        board.removeBuilding(mobile);
        check(board, "Its removal");

        assertThrows(UnsupportedOperationException.class, () -> board.getBuildingsVector().clear());
    }

    /** What the other board has for the building. */
    private static IBuilding theSame(IBuilding building, Board other) {
        return Collections.list(other.getBuildings()).stream().filter(building::equals).findFirst().orElseThrow();
    }

    /** The same objects in the same order, in each hex of the board and around it. */
    private static void check(Board board, String after) {
        var buildings = Collections.list(board.getBuildings());
        assertTrue(buildings.stream().anyMatch(BuildingTerrain.class::isInstance), after);
        for (Coords at : hexes(board)) {
            var searched = buildings.stream().filter(building -> building.isIn(at)).toList();
            var found = board.getBuildingsAt(at);
            assertEquals(searched.size(), found.size(), () -> after + ", " + at + ": " + searched + ", " + found);
            for (int i = 0; i < found.size(); i++) { assertSame(searched.get(i), found.get(i), after + ", " + at); }
        }
        assertEquals(List.of(), board.getBuildingsAt(null));
    }

    private static List<Coords> hexes(Board board) {
        var hexes = new ArrayList<Coords>();
        for (int x = -1; x <= board.getWidth(); x++) {
            for (int y = -1; y <= board.getHeight(); y++) { hexes.add(new Coords(x, y)); }
        }
        return hexes;
    }

    private static Board serialized(Board board) {
        try {
            var bytes = new ByteArrayOutputStream();
            try (var output = new ObjectOutputStream(bytes)) { output.writeObject(board); }
            try (var input = new ObjectInputStream(new ByteArrayInputStream(bytes.toByteArray()))) { return (Board) input.readObject(); }
        } catch (IOException | ClassNotFoundException exception) {
            throw new AssertionError(exception);
        }
    }
}
