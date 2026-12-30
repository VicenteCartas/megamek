/* Copyright (C) 2026 The MegaMek Team. SPDX-License-Identifier: GPL-3.0-or-later */
package megamek.client.bot.princess;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

import megamek.common.board.Coords;
import megamek.common.enums.MoveStepType;
import megamek.common.game.Game;
import megamek.common.moves.MovePath;
import megamek.common.units.Entity;

/**
 * Whether a unit up on a structure (a bridge, a walkable surface, a roof) gets off it: hex by hex, each a legal move from
 * a standstill, until it is on the ground or clear of every structure. For one unit and one choice of where it deploys,
 * as what is known of one place then answers for others.
 */
final class WayDown {
    private record Place(Coords coords, int height) { }

    private final Game game;
    private final Entity unit;
    private final Map<Place, Boolean> known = new HashMap<>();

    WayDown(Game game, Entity unit) {
        this.game = game;
        this.unit = unit;
    }

    boolean isFor(Entity other) {
        return unit == other;
    }

    boolean from(Coords coords, int height) {
        Place start = new Place(coords, height);
        if (known.containsKey(start)) {
            return known.get(start);
        }
        Set<Place> reached = new HashSet<>(Set.of(start));
        Deque<Place> open = new ArrayDeque<>(reached);
        while (!open.isEmpty()) {
            for (Place next : stepsFrom(open.poll())) {
                if (isDown(next) || known.getOrDefault(next, false)) {
                    known.put(start, true);
                    return true;
                }
                if (!known.containsKey(next) && reached.add(next)) {
                    open.add(next);
                }
            }
        }
        reached.forEach(place -> known.put(place, false));
        return false;
    }

    private boolean isDown(Place place) {
        return (place.height() <= 0) || (game.getBoard(unit).getStructureUnder(place.coords(), place.height()) == null);
    }

    private List<Place> stepsFrom(Place place) {
        return stoodAt(unit, place.coords(), place.height(), () -> {
            List<Place> steps = new ArrayList<>();
            for (int facing = 0; facing < 6; facing++) {
                unit.setFacing(facing);
                MovePath path = startPath(game, unit);
                path.addStep(MoveStepType.FORWARDS);
                if (path.isMoveLegal()) {
                    steps.add(new Place(path.getFinalCoords(), path.getFinalElevation()));
                }
            }
            return steps;
        });
    }

    /** The start of the unit's paths from where it stands: it jumps if it can. */
    static MovePath startPath(Game game, Entity unit) {
        MovePath path = new MovePath(game, unit);
        if (unit.getAnyTypeMaxJumpMP() > 0) {
            path.addStep(MoveStepType.START_JUMP);
        }
        return path;
    }

    /** What {@code judge} finds with the unit at the place. It is put back after: one with a position counts as on the board. */
    static <T> T stoodAt(Entity unit, Coords coords, int height, Supplier<T> judge) {
        Coords position = unit.getPosition();
        int elevation = unit.getElevation(), facing = unit.getFacing();
        unit.setPosition(coords);
        unit.setElevation(height);
        try {
            return judge.get();
        } finally {
            unit.setPosition(position);
            unit.setElevation(elevation);
            unit.setFacing(facing);
        }
    }
}
