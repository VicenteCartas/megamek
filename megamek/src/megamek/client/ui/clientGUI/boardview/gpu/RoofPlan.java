/* Copyright (C) 2026 The MegaMek Team. SPDX-License-Identifier: GPL-3.0-or-later */
package megamek.client.ui.clientGUI.boardview.gpu;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.function.IntPredicate;
import java.util.stream.Stream;

import megamek.common.board.Coords;

/**
 * What the roof of a whole building carries (a kit variant's {@code plan}, in place of the {@code fittings} its hexes
 * pick one by one). It lies along the building's longest wall, and where the building bends each of its arms lies its own
 * way: a strip on the arm's longest straight run of hexes, its main feature, parted by courts; the other rows of hexes in
 * patches, two rows wide and as long as the strip's parts, each a field of one kind, what stands on it between its two
 * rows, or, one in three, the bare deck; and pieces along the walls. One building here is what a roof shows as one: the
 * connected hexes of a design whose roofs stand level.
 *
 * <p>Every piece lies on its own hex, so a hex that falls takes its own and changes nothing beside it: it falls as it is
 * hit, before any new terrain ({@code VulkanFalls}).
 *
 * <p>{@code layouts} are the pieces by name, each laid out as one of the {@code fittings} is, about its hex's middle with
 * the building running north. A strip's and a field's are for the half of a hex to its north edge, first its east's end,
 * then its west's: {@code on} into the next hex, {@code cut} before a line that parts them there, to the {@code edge} of a
 * hex linked there or the front of a wing, into the {@code notch} beside a linked side or to the {@code slant} between two
 * unlinked ones: {@code strip-<N>-<end>-<end>}, {@code field-<N>-<end>-<wide|wall>-<end>-<wide|wall>}, {@code wide} with
 * what stands beside its patch's other row, else narrow. Before a line stand a {@code court-N} at a strip's end and a
 * {@code joint-N} at a field's, {@code bay-N} in the hex's east corner between a patch's two rows, {@code wall-N}
 * along a straight wall in the east, {@code alone-N} on a building of a single hex. {@code courts}: at every so many
 * joints. {@code walls}: how many hexes apart the pieces along the walls stand at least. The kit's roof has a run for each
 * way a building can lie, its deck laid along it.
 */
record RoofPlan(int courts, int walls, Map<String, Map<String, List<double[]>>> layouts) {
    /** Of so many patches one is bare. */
    private static final int PATCHES = 3;
    /** The fewest hexes that lie another way than what they are part of. */
    private static final int ARM = 8;

    /** One layout on a hex's roof, turned clockwise by {@code turn} sixths. */
    record Fitting(String name, int turn) { }

    /** A hex's roof: the way its part of the building lies, whose run it takes (-1: any), and its equipment. */
    record Roof(int way, List<Fitting> fittings) {
        private void add(RoofPlan plan, String name, int turn) {
            if (plan.layouts.containsKey(name)) { fittings.add(new Fitting(name, turn % 6)); }
        }
    }

    /**
     * A hex as its building was built: a collapsed one keeps its asset, links and height, in its ruin or, until the rules
     * bring that, in what shaped its ground.
     */
    private record Member(BoardScene.Tile tile, int links, float top) {
        static Member of(BoardScene scene, BoardScene.Tile tile, String asset) {
            Member result = null;
            for (var feature : Stream.concat(tile.features().stream(), tile.footing().objects().stream()).toList()) {
                if (!feature.asset().equals(asset) || feature.decoration() != null
                      || result != null && !feature.buildingRubble()) { continue; }
                result = new Member(tile, tile.cover().structure() != 0 ? ConnectedKit.links(scene, tile) : feature.connections(),
                      tile.elevation() + feature.elevation() + feature.height());
            }
            return result;
        }

        boolean linked(int direction) { return (links & 1 << direction % 6) != 0; }

        boolean level(int direction, Member other) {
            return other != null && other.top == top && linked(direction) && other.linked(direction + 3);
        }

        /** Whether the roof reaches the hex's edge there: a linked side, or the front of a wing with one link. */
        boolean deep(int direction) { return linked(direction) || links == 1 << (direction + 3) % 6; }

        /** Objects placed by hand on a roof take the place of its equipment. */
        boolean free() {
            return tile.features().stream().map(BoardScene.Feature::decoration).noneMatch(object -> object != null
                  && object.placement().level(tile.elevation(), on -> on.equals("building") ? top : Double.NaN) >= top);
        }

        /** Which row along a way it stands in, counted to the right. */
        int rows(int way) { return (int) Math.round((along(way + 1) + along(way + 2)) / 1.5); }

        /** How far it stands along a way, in hexes. */
        double along(int direction) {
            double angle = Math.toRadians(90 - 60 * direction);
            return (BoardGeometry.centerX(tile.coords()) * Math.cos(angle) + BoardGeometry.centerY(tile.coords()) * Math.sin(angle))
                  / BoardGeometry.TILE_HEIGHT;
        }
    }

    /** A part of a building that lies one way. */
    private record Arm(int way, Map<Coords, Member> roofs) { }

    /** A building of one hex, standing alone. */
    Roof alone(long seed) { return new Roof(0, pick("alone", 0, new SplittableRandom(seed).nextInt(1 << 16))); }

    /**
     * The roof of every hex of the building {@code start} is part of, alike from each of its hexes. A collapse
     * takes only what touches the fallen hex: the plan stays that of the building as it was.
     */
    Map<Coords, Roof> lay(BoardScene scene, BoardScene.Tile start, String asset, boolean square) {
        Map<Coords, Member> roofs = new HashMap<>();
        roofs.put(start.coords(), Member.of(scene, start, asset));
        var members = new BitSet();
        ConnectedKit.connected(scene, start, members, (from, direction, to) -> roofs.get(from.coords())
              .level(direction, roofs.computeIfAbsent(to.coords(), at -> Member.of(scene, to, asset))));
        // In board order, whichever hex the search began with.
        List<Member> building = members.stream().mapToObj(at -> roofs.get(scene.tiles().get(at).coords())).toList();
        long seed = GpuBuilding.seed(building.getFirst().tile.coords(), asset);
        if (building.size() == 1 && building.getFirst().links == 0) {
            return Map.of(start.coords(), building.getFirst().free() ? alone(seed) : new Roof(0, List.of()));
        }
        var random = new SplittableRandom(seed);
        Map<Coords, Roof> result = new HashMap<>();
        List<Member> strips = new ArrayList<>();
        for (var arm : arms(scene, roofs, building, square ? 0 : way(scene, roofs, building, random), square)) {
            strips.addAll(lay(scene, arm, asset, square, random, result));
        }
        List<Coords> taken = new ArrayList<>();
        for (var roof : building) {
            var at = roof.tile.coords();
            for (int side = 0; side < 6; side++) {
                // Between two unlinked sides and beside two linked ones the wall runs straight on.
                if (walls > 0 && !strips.contains(roof) && roof.free() && (!square || side % 3 == 1) && !roof.linked(side)
                      && !roof.linked(side + 1) && roof.linked(side + 2) && roof.linked(side + 5)
                      && taken.stream().allMatch(other -> other.distance(at) >= walls)) {
                    result.get(at).fittings.addAll(pick("wall", side + 5, new SplittableRandom(GpuBuilding.seed(at, asset)).nextInt(1 << 16)));
                    taken.add(at);
                }
            }
        }
        return result;
    }

    /** Lays the strip and the fields of a part of a building into {@code result}. Returns the hexes of its strip, which goes on beyond an object in its way. */
    private List<Member> lay(BoardScene scene, Arm arm, String asset, boolean square, SplittableRandom random, Map<Coords, Roof> result) {
        int way = arm.way;
        var roofs = arm.roofs;
        for (var at : roofs.keySet()) { result.put(at, new Roof(way, new ArrayList<>())); }
        var rows = rows(scene, roofs, way);
        if (rows.isEmpty()) { return List.of(); }
        List<Member> run = List.of();
        double best = Double.NEGATIVE_INFINITY, x = middle(roofs.values(), true), y = middle(roofs.values(), false);
        for (var row : rows) {
            // The most hexes, then the deepest ends, then the nearest to the middle.
            double score = 1000 * row.size() + (row.getFirst().deep(way + 3) ? 100 : 0) + (row.getLast().deep(way) ? 100 : 0)
                  - Math.hypot(middle(row, true) - x, middle(row, false) - y) / BoardGeometry.TILE_HEIGHT;
            if (score > best) {
                best = score;
                run = row;
            }
        }
        int fields = square ? 0 : count("field"), strip = random.nextInt(1 << 16) % Math.max(1, count("strip"));
        int shift = random.nextInt(1 << 16), field = random.nextInt(1 << 16), first = run.getFirst().rows(way);
        Set<Integer> across = new HashSet<>();
        for (var row : rows) { across.add(row.getFirst().rows(way) - first); }
        for (var row : rows) {
            for (int i = 0; i < row.size(); i++) {
                var at = row.get(i);
                var roof = result.get(at.tile.coords());
                int off = at.rows(way) - first, part = parts(run, run.getFirst(), at, way);
                // Two rows and the length between two lines make a patch; on either side of the run they begin with another.
                int patch = Math.floorMod(shift + part + (Math.abs(off) - 1) / 2 + (off > 0 ? 1 : 0), PATCHES);
                int other = off % 2 == 0 ? off - Integer.signum(off) : off + Integer.signum(off);
                // The last row of an odd number stands beside whatever is there.
                IntPredicate beside = side -> {
                    var there = next(scene, roofs, at, way + side);
                    return there != null && (there.rows(way) - first == other || !across.contains(other));
                };
                if (off != 0 && (fields == 0 || patch == 0)) { continue; }
                var bays = new SplittableRandom(GpuBuilding.seed(at.tile.coords(), asset));
                for (int half = 0; half < 6; half += 3) {
                    int next = half == 0 ? i + 1 : i - 1;
                    boolean on = next >= 0 && next < row.size(), cut = on && parts(run, at, row.get(next), way) != 0;
                    var name = new StringBuilder(off == 0 ? "strip-" + strip : "field-" + (field + patch) % fields);
                    for (int side = 1; side < 6; side += 4) {
                        name.append('-').append(end(at, way + half, side, on, cut, square));
                        if (off != 0) { name.append(beside.test(half + side) ? "-wide" : "-wall"); }
                    }
                    roof.add(this, name.toString(), way + half);
                    // Another on the line's other side.
                    if (cut) { roof.fittings.addAll(pick(off == 0 ? "court" : "joint", way + half, part)); }
                    if (off != 0 && beside.test(half + 1) && beside.test(half + 2)) {
                        roof.fittings.addAll(pick("bay", way + half, bays.nextInt(1 << 16)));
                    }
                }
            }
        }
        return rows.stream().filter(row -> row.getFirst().rows(way) == first).flatMap(List::stream).toList();
    }

    /**
     * A building's arms. A hex lies the building's way, unless its row is at least twice as long another way; what is too
     * small for an arm goes with one beside it.
     */
    private static List<Arm> arms(BoardScene scene, Map<Coords, Member> roofs, List<Member> building, int way, boolean square) {
        Map<Coords, Integer> ways = new HashMap<>();
        for (var at : building) {
            int right = length(scene, roofs, at, way + 1), left = length(scene, roofs, at, way + 2);
            boolean turned = !square && Math.max(right, left) >= 2 * length(scene, roofs, at, way);
            ways.put(at.tile.coords(), turned ? (left > right ? way + 2 : way + 1) % 3 : way);
        }
        List<Arm> arms = new ArrayList<>();
        Map<Coords, Arm> parts = new HashMap<>();
        for (var first : building) {
            if (parts.containsKey(first.tile.coords())) { continue; }
            var members = new BitSet();
            ConnectedKit.connected(scene, first.tile, members, (from, direction, to) -> next(scene, roofs, roofs.get(from.coords()), direction) != null
                  && ways.get(from.coords()).equals(ways.get(to.coords())));
            if (members.cardinality() < ARM) { continue; }
            arms.add(new Arm(ways.get(first.tile.coords()), new LinkedHashMap<>()));
            members.stream().forEach(at -> parts.put(scene.tiles().get(at).coords(), arms.getLast()));
        }
        if (arms.isEmpty()) {
            arms.add(new Arm(way, new LinkedHashMap<>()));
            parts.put(building.getFirst().tile.coords(), arms.getFirst());
        }
        while (parts.size() < building.size()) {
            for (var at : building) {
                for (int direction = 0; direction < 6; direction++) {
                    var beside = next(scene, roofs, at, direction);
                    var arm = beside == null ? null : parts.get(beside.tile.coords());
                    if (arm != null) { parts.putIfAbsent(at.tile.coords(), arm); }
                }
            }
        }
        // In board order again.
        for (var at : building) { parts.get(at.tile.coords()).roofs.put(at.tile.coords(), at); }
        return arms;
    }

    /** How many hexes the row through one is long. */
    private static int length(BoardScene scene, Map<Coords, Member> roofs, Member through, int way) {
        int length = 1;
        for (int direction = way; direction < way + 6; direction += 3) {
            for (var at = next(scene, roofs, through, direction); at != null; at = next(scene, roofs, at, direction)) { length++; }
        }
        return length;
    }

    /** The way of the building's longest straight wall, any of several. */
    private static int way(BoardScene scene, Map<Coords, Member> roofs, List<Member> building, SplittableRandom random) {
        List<Integer> ways = new ArrayList<>();
        int longest = 0;
        for (int direction = 0; direction < 3; direction++) {
            for (var first : building) {
                for (int side = 1; side < 6; side += 3) {
                    int length = 0;
                    for (var at = first; at != null && !at.linked(direction + side) && !at.linked(direction + side + 1); at = next(scene, roofs, at, direction)) { length++; }
                    if (length > longest) { ways.clear(); }
                    if (length >= longest && !ways.contains(direction)) { ways.add(direction); }
                    longest = Math.max(longest, length);
                }
            }
        }
        return ways.get(random.nextInt(ways.size()));
    }

    /** The straight rows of free hexes along a way, each from its first hex. */
    private static List<List<Member>> rows(BoardScene scene, Map<Coords, Member> roofs, int way) {
        List<List<Member>> result = new ArrayList<>();
        for (var first : roofs.values()) {
            if (!first.free() || free(next(scene, roofs, first, way + 3))) { continue; }
            List<Member> row = new ArrayList<>();
            for (var at = first; free(at); at = next(scene, roofs, at, way)) { row.add(at); }
            result.add(row);
        }
        return result;
    }

    private static boolean free(Member roof) { return roof != null && roof.free(); }

    /** How many of the lines that part a building across its run, each through a court, lie between two hexes. */
    private int parts(List<Member> run, Member from, Member to, int way) {
        if (courts <= 0) { return 0; }
        // The courts stand evenly about the run's middle, a line half a hex past the hex before it.
        double first = run.getFirst().along(way) + Math.max(0, (run.size() - 2) % courts / 2);
        return (int) (Math.ceil((to.along(way) - first - .25) / courts) - Math.ceil((from.along(way) - first - .25) / courts));
    }

    private static Member next(BoardScene scene, Map<Coords, Member> roofs, Member at, int direction) {
        var tile = scene.neighbor(at.tile, direction % 6);
        var there = tile == null ? null : roofs.get(tile.coords());
        return at.level(direction, there) ? there : null;
    }

    private static double middle(Collection<Member> roofs, boolean across) {
        return roofs.stream().map(roof -> roof.tile.coords())
              .mapToDouble(at -> across ? BoardGeometry.centerX(at) : BoardGeometry.centerY(at)).average().orElse(0);
    }

    /** How a half of a hex ends in a direction, on the {@code side} (1 or 5 sixths on) of its middle line. */
    private static String end(Member at, int direction, int side, boolean on, boolean cut, boolean square) {
        return cut ? "cut" : on ? "on" : square || at.deep(direction) ? "edge" : at.linked(direction + side) ? "notch" : "slant";
    }

    /** One of a kind's layouts, the {@code number}th round. */
    private List<Fitting> pick(String kind, int turn, int number) {
        int count = count(kind);
        return count == 0 ? List.of() : List.of(new Fitting(kind + "-" + Math.floorMod(number, count), turn % 6));
    }

    /** How many layouts a kind has: {@code kind-N}, or names that begin with it. */
    private int count(String kind) {
        int count = 0;
        while (numbered(kind + "-" + count)) { count++; }
        return count;
    }

    private boolean numbered(String name) {
        String named = name + "-";
        return layouts.keySet().stream().anyMatch(key -> key.equals(name) || key.startsWith(named));
    }
}
