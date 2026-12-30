/* Copyright (C) 2026 The MegaMek Team. SPDX-License-Identifier: GPL-3.0-or-later */
package megamek.client.ui.clientGUI.boardview.gpu;

import static megamek.client.ui.clientGUI.boardview.gpu.GeneratedMesh.clip;

import java.awt.geom.AffineTransform;
import java.awt.geom.Area;
import java.awt.geom.Line2D;
import java.awt.geom.Path2D;
import java.awt.geom.PathIterator;
import java.io.File;
import java.lang.ref.WeakReference;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.IntPredicate;

import megamek.common.Configuration;
import megamek.common.board.BoardGenerator;
import megamek.common.board.Coords;
import megamek.common.board.HexTile;
import megamek.logging.MMLogger;
import org.megamek.render.FloatArray;
import org.megamek.render.math.BoundingBox;
import org.megamek.render.math.ConvexHull;
import org.megamek.render.math.Matrix4;
import org.megamek.render.math.Triangulation;
import org.megamek.render.math.Vector3;

/**
 * Domed multi-hex buildings ({@code models/buildings/README.md}): one design generated over a whole building instead of
 * a model per hex. Every hex draws only its own share, so drawing, picking, clearance and a collapsed hex stay per hex,
 * and neighbouring shells meet exactly on their hexsides. A corner's owning facade keeps its complete pillar relief
 * across the cut. The domes stand on a plinth over the building, fitted to its
 * heights ({@link #fits}), each hex taking the part over its own hex; a hex outside every podium is an annex: the
     * plinth and, at its own height, a corridor following connected sides or a single terminal module ({@link #module}). The lunar habitats are a connected kit instead
 * ({@code buildings/lunar_habitat}).
 * Coordinates are model units (a level {@link GpuBuilding#LEVEL_HEIGHT} high) about the hex centre on its own ground.
 */
final class BoardMultiHexBuilding {
    /**
     * Its levels of detail, one a {@link TreeLod#PROPS} band: the near one; the shapes as they stand without what shows
     * under a third of a pixel ({@link #detail}), fasteners and the sides of facade relief; and the farthest, with plainer
     * struts, ring beam, tubes and window bands besides.
     */
    static final int LODS = 3;
    /** How far a facade stands back from a hexside the building does not connect across. */
    static final float SETBACK = 4;
    /** A dome's plinth above the highest ground under it, and the podium's margin for its projecting supports. */
    static final float PLINTH = 6, DOME_MARGIN = SETBACK + 4;
    /** A lone peak's glass rises this share of its foot's radius, and no dome's less than the least share. */
    static final float DOME_RISE = .62f, LEAST_RISE = .4f;
    /**
     * The podium round a dome's foot, a ring building on a regular twelve-sided outline whose corners lie on the fit's
     * circle: its width as a share of that circle's radius, within bounds. Armored piers support all twelve corners.
     */
    private static final float PODIUM_WIDTH = .12f, PODIUM_LEAST = 6.5f, PODIUM_MOST = 12;
    /** The turn from one flat side of the podium to the next: the first faces +x, so six of them face the hexsides' ways. */
    private static final double BAY = Math.PI / 6;
    /** The distance to a flat side's middle as a share of the corners' radius. */
    private static final float CORNER = (float) Math.cos(BAY / 2);
    /**
     * As on the printed lunar map a building stands out over the level, empty hexes beside it ({@link Member#open}): the
     * room its podium leaves a unit at such a hex's middle, and its gates inside the hexside; how far its wings go over.
     */
    private static final float UNIT_ROOM = 20, GATE_ROOM = 13, WING_OVER = 10;
    static final String FIN_MATERIAL = "structures/common/safety-yellow";
    /** The smallest dome worth drawing (a lone hex's fits); a footprint too narrow for any stands as annexes. */
    private static final float MIN_DOME = 16;
    /** A corridor's half width, how far a dead end reaches past its hex's middle, the cut of its corners; its cap's bevel, in and up. */
    private static final float MODULE_HALF = 15, DEAD_END = 17, MODULE_CHAMFER = 4, BEVEL = 3.8f, BEVEL_RISE = 2.2f;
    /**
     * A tower's half width in its run and at the run's end, its share of the podium at most, and the cut of its front's
     * corners and of a deck's end ({@link Wing}).
     */
    private static final float TOWER_HALF = 25, BASTION_HALF = 32, TOWER_SHARE = .66f, TOWER_CUT = 8;
    /** Geodesic strut length the frequency aims at, and the struts' cross-section. */
    private static final float STRUT_LENGTH = 11, STRUT_WIDTH = .75f, STRUT_OUT = .5f, STRUT_IN = .4f;
    private static final float LEVEL = GpuBuilding.LEVEL_HEIGHT;
    private static final float WIDTH = HexTile.MODEL_WIDTH, HEIGHT = HexTile.HEIGHT;
    /** Two panel rows per texture repeat: one framed cladding bay per storey. */
    private static final float WALL_REPEAT = 2 * LEVEL;
    /** A facade's bay, a window over a panel; what it leaves either side of them; the wall a corner's post covers. */
    private static final float WALL_BAY = LEVEL / 2, WALL_GAP = .8f, WALL_POST = 1.7f;
    /** Two 18-unit roof panels with a finer 4.5-unit grid. Passage skins retain their separate 9-unit basis. */
    private static final float ROOF_REPEAT = 36, PASSAGE_REPEAT = 9;
    private static final float EPSILON = 1e-3f;

    // Board materials (textures/<name>.tres); their .tres files give every finish, transparency included.
    static final String WALL = "structures/lunar/dome-cladding", ROOF = "structures/lunar/dome-deck",
          PLINTH_MATERIAL = "structures/lunar/regolith-concrete", FRAME = "structures/lunar/dome-frame",
          GLASS = "structures/lunar/dome-glass", GARDEN = "structures/lunar/biodome-garden",
          PIER = "structures/common/matte-steel", HARDWARE = "structures/lunar/dome-trim", WINDOW = "structures/lunar/dome-window",
          LIGHT = "structures/lunar/dome-light", MARKER = "structures/lunar/dome-marker",
          PLATE = "structures/common/painted-render", PAVING = "structures/common/white-stone",
          DECK = "structures/frontier/plating", WATER = "structures/common/reflective-glass",
          LAWN = "terrain/surfaces/grassland-ground";
    /**
     * How light these pale finishes stand, over their vertices' shade: grey armor, its darker joints and trim, and
     * charcoal piers. Their hue is the building's own colour, stored in the board file.
     */
    private static final Map<String, Float> PAINT = Map.of(PLATE, .75f, WALL, .68f, HARDWARE, .52f, PIER, .335f);
    /** The roof under its armor plates, seen in their joints, and from far, where the plates merge into it. */
    private static final float ROOF_JOINT = .27f, ROOF_FAR = .47f;

    private static final MMLogger LOGGER = MMLogger.create(BoardMultiHexBuilding.class);

    private BoardMultiHexBuilding() { }

    enum Design {
        /** A geodesic glass dome on a plinth. */
        DOME,
        /** A geodesic glass dome over a garden. */
        BIODOME;

        final String asset = "buildings/multihex/" + name().toLowerCase(Locale.ROOT);
    }

    static boolean supports(String asset) {
        return BoardGenerator.of(asset) == BoardGenerator.MULTI_HEX_BUILDING;
    }

    static Design design(String asset) {
        for (Design design : Design.values()) {
            if (design.asset.equals(asset)) { return design; }
        }
        throw new IllegalArgumentException("Invalid multi-hex building asset: " + asset);
    }

    /**
     * A dome over this hex: its centre relative to the hex centre, its glass's foot radius, the heights of its plinth,
     * of the podium roof its glass rises from and of its apex over the hex's ground, its geodesic frequency (even, so
     * the base is a vertex ring), and its building's entrances, seven numbers each: x and y relative to its centre (a
     * gate's door, an airlock's back), the way it faces, its floor above the foot, 1 for a vehicle gate ({@link #gate})
     * and 0 for an airlock, whose tube ({@link #bellows}) joins the podium, and how far a wing's gate stands from its
     * hex's centre (0: a gate of the podium, {@link #passage}), the ring building
     * round its foot whose twelve-sided outline has its corners {@code podium} from the centre and its {@code wings};
     * {@code seed} settles its plots and fittings alike for every hex.
     */
    record Dome(float x, float y, float radius, float foot, float ring, float apex, int frequency, float podium,
          List<Float> entrances, List<Wing> wings, List<Float> pierFeet, long seed) {
        Dome {
            entrances = List.copyOf(entrances);
            wings = List.copyOf(wings);
            pierFeet = List.copyOf(pierFeet);
        }

        /** The dome about its own centre and foot: what all its hexes share. */
        Dome centred() {
            return new Dome(0, 0, radius, 0, ring - foot, apex - foot, frequency, podium, entrances, wings,
                  pierFeet.stream().map(height -> height - foot).toList(), seed);
        }

        /** The podium's ring's height above the foot: where the glass meets its roof. */
        float height() { return ring - foot; }

        /** The glass's height at {@code from} the centre (inside the foot's radius). */
        float glass(float from) { return BoardMultiHexBuilding.glass(radius, ring, apex, from); }

        /** The way the glass faces at a point of it. */
        Vector3 normal(Vector3 at) {
            float rise = apex - ring;
            return new Vector3((at.x - x) / (radius * radius), (at.y - y) / (radius * radius), (at.z - ring) / (rise * rise)).nor();
        }

    }

    /**
     * A wing of the ring building over hexes beside its podium, about the dome's centre and foot, as round the printed
     * lunar map's domes: a deck along the lowest roofs of a run of hexes ({@code facing} null), or the tower of a higher
     * hex that stands through it and beyond it, facing outward. {@code feet}: how high each edge's wall starts, on the
     * ground (0) or on the roof beyond it; no lower than {@code top} where a higher part joins and no wall shows.
     * {@code middles}: the centres of the hexes at this height.
     */
    record Wing(List<Point> outline, List<Float> feet, float top, List<Point> middles, Point facing) {
        Wing {
            outline = List.copyOf(outline); feet = List.copyOf(feet); middles = List.copyOf(middles);
        }

        boolean wall(int edge) { return feet.get(edge) < top - EPSILON; }

        /** The outline about a hex whose dome's centre lies at (x, y). */
        List<float[]> about(float x, float y) {
            return outline.stream().map(point -> new float[] { x + point.x(), y + point.y() }).toList();
        }
    }

    /**
     * Derived from the captured board; shared by drawing, picking and clearance. {@code top}: the shell's height,
     * {@code reach}: how high it connects towards each board direction (model units, 0 where a facade closes it);
     * {@code annex}: a domed building's hex outside every podium, whose share is the plinth, corridors and the domes'
     * wings over it. {@code ground}: what this hex draws of the domes and their wings, its own ground and the nearest of
     * the empty hexes' beside it.
     */
    record Layout(Design design, float top, List<Float> reach, List<Dome> domes, List<Gear> gear, boolean annex,
          List<Tunnel> tunnels, List<Gate> corridorGates, List<Point> ground) {
        Layout {
            ground = List.copyOf(ground);
            domes = List.copyOf(domes);
            reach = List.copyOf(reach);
            gear = List.copyOf(gear);
            tunnels = List.copyOf(tunnels);
            if (!tunnels.isEmpty() && !domes.isEmpty()) {
                List<Cap> caps = new ArrayList<>(tunnels.stream().flatMap(tunnel -> tunnel.caps().stream()).distinct().toList());
                for (Dome dome : domes) { if (reaches(dome, hex())) { caps.addAll(domeCaps(dome)); } }
                var nearby = List.copyOf(caps);
                tunnels = tunnels.stream().map(tunnel -> tunnel.withCaps(nearby)).toList();
            }
            corridorGates = List.copyOf(corridorGates);
        }

        boolean block() { return domes.isEmpty() && tunnels.isEmpty(); }

        float[] blockReach() {
            float[] heights = new float[6];
            for (int direction = 0; direction < 6; direction++) { heights[direction] = reach.get(direction); }
            return heights;
        }
    }

    record Point(float x, float y) { }

    record Gate(float x, float y, float ux, float uy, float floor) { }

    /** A facade support owned by one share; turns retain both adjoining wall normals, flat posts repeat one. */
    record Corner(Point at, Point normal, Point side, float bottom, boolean external, boolean flat, Chamfer chamfer) { }

    /** One exposed corner cut, shared by its shell and its complete armored support. */
    record Chamfer(Point at, Point normal, Point side, float reach, float firstBottom, float sideBottom) {
        float bottom() { return Math.max(firstBottom, sideBottom); }
        Point a() { return new Point(at.x() + normal.y() * reach, at.y() - normal.x() * reach); }
        Point b() { return new Point(at.x() - side.y() * reach, at.y() + side.x() * reach); }

        /** The removed wedge extends beyond the original walls so their relief is cut with the shell. */
        Area removed() {
            var a = a(); var b = b();
            float[] pa = { a.x(), a.y() }, pb = { b.x(), b.y() }, origin = { at.x(), at.y() };
            // The existing height-step facade is inset 1.1 units. Cover that offset, without reaching another wing.
            var line = shifted(pa, pb, 0);
            return area(List.of(meet(line, shifted(pa, origin, -1.2f)),
                  meet(line, shifted(origin, pb, -1.2f)), cornerPoint(origin, normal, side, 1.2f, 1.2f)));
        }
    }

    private record Facade(List<Corner> supports, List<Chamfer> chamfers) { }

    /** The actual cap envelope, plus its source profile for the existing fitted-plate texture axes. */
    private record Cap(List<Point> outline, float bottom, float top, List<Point> profile) {
        Cap {
            outline = List.copyOf(outline); profile = List.copyOf(profile);
        }

        Cap(List<float[]> outline, float bottom, float top) { this(points(outline), bottom, top, points(outline)); }

        boolean blocks(float x, float y, float z, float clearance) {
            if (z < bottom - EPSILON || z > top + EPSILON) { return false; }
            boolean inside = false;
            for (int edge = 0; edge < outline.size(); edge++) {
                Point a = outline.get(edge), b = outline.get((edge + 1) % outline.size());
                if (Line2D.ptSegDistSq(a.x(), a.y(), b.x(), b.y(), x, y) <= clearance * clearance) { return true; }
                if ((a.y() > y) != (b.y() > y) && x < (b.x() - a.x()) * (y - a.y()) / (b.y() - a.y()) + a.x()) { inside = !inside; }
            }
            return inside;
        }
    }

    /** One separate contour of a roof with its size, and the direction its panels follow. */
    record Terrace(Area area, double size, Point axis) { }

    /**
     * Joined board-space facades at one roof height: its terraces, the smallest first, and each hex's posts along its
     * straight exterior walls.
     */
    record RoofTier(List<Terrace> terraces, Map<Coords, List<Corner>> posts) {
        /** The panel direction of the smallest terrace {@code local} lies on. */
        Point axis(Area local) {
            for (Terrace terrace : terraces) {
                if (!terrace.area().intersects(local.getBounds2D())) { continue; }
                Area shared = new Area(terrace.area()); shared.intersect(local);
                if (!shared.isEmpty()) { return terrace.axis(); }
            }
            return new Point(1, 0);
        }
    }

    /** A winding-aware turn of a board-space outline, before assigning its exposed height and material. */
    private record Turn(Point at, Point normal, Point side, boolean convex, float cutback) { }

    /** One corridor outline clipped to this hex; each edge opens up to its neighbour's roof, or zero for a wall. */
    record Tunnel(List<Point> outline, List<Float> openings, float foot, float top, Point origin, List<Corner> corners,
          List<Chamfer> chamfers, Point roofAxis, Map<Chamfer, Point> lowerRoofAxes, List<Cap> caps) {
        Tunnel {
            outline = List.copyOf(outline); openings = List.copyOf(openings);
            corners = List.copyOf(corners); chamfers = List.copyOf(chamfers);
            lowerRoofAxes = Map.copyOf(lowerRoofAxes); caps = List.copyOf(caps);
        }

        Tunnel(List<Point> outline, List<Float> openings, float foot, float top, Point origin, List<Corner> corners,
              List<Chamfer> chamfers, Point roofAxis, Map<Chamfer, Point> lowerRoofAxes) {
            this(outline, openings, foot, top, origin, corners, chamfers, roofAxis, lowerRoofAxes, List.of());
        }

        Tunnel withCaps(List<Cap> nearby) {
            return new Tunnel(outline, openings, foot, top, origin, corners, chamfers, roofAxis, lowerRoofAxes, nearby);
        }
    }

    private record Link(Point from, Point to, int firstDome, int secondDome, float top) { }

    /** Temporary board-space footprint used to union corridors and solid three-way junctions before clipping. */
    private record Span(Area footprint, float top) { }

    /** What corridors dock into, a podium or a wing: its outline and roof in board space. */
    private record Bulk(List<float[]> outline, float top) {
        boolean near(float x, float y, float by) {
            if (area(outline).contains(x, y)) { return true; }
            for (int side = 0; side < outline.size(); side++) {
                float[] a = outline.get(side), b = outline.get((side + 1) % outline.size());
                if (Line2D.ptSegDist(a[0], a[1], b[0], b[1], x, y) < by) { return true; }
            }
            return false;
        }
    }

    /** One connected corridor footprint and the roof actually drawn over it, before opening its shared cuts. */
    private record Corridor(List<Point> outline, float top) { }

    /** A corridor on its hex: how high each edge opens, and the board-space area inside its facades. */
    private record Share(Corridor corridor, List<Float> openings, Area facade) { }

    /** A support piece on the share: its node in the equipment kit, its origin, its turn clockwise in degrees, its size. */
    record Gear(String piece, float x, float y, float z, float angle, float scale) {
        Gear(String piece, float x, float y, float z, float angle) { this(piece, x, y, z, angle, 1); }
    }

    /** The support pieces' kit (tools/buildings/lunar_equipment.py) and each piece's near bounds. */
    record Equipment(List<RigidGlb.Data> lods, Map<String, BoundingBox> bounds) { }

    /**
     * A hex of a building: its board position, ground and top in levels; a ghost is a collapsed hex it still names.
     * {@code open}: the directions whose hexes are level with it and hold nothing, {@code roads}: those a road or a rail
     * arrives from.
     */
    record Member(Coords coords, int elevation, int top, boolean ghost, int exits, int open, int roads) {
        Member(Coords coords, int elevation, int top, boolean ghost, int exits) { this(coords, elevation, top, ghost, exits, 0, 0); }
        Member(Coords coords, int elevation, int top, boolean ghost) { this(coords, elevation, top, ghost, 63); }

        boolean open(int direction) { return (open & 1 << direction) != 0; }
    }

    /**
     * A dome fitted to a footprint: the centre (board model coordinates), the foot radius, the ground it stands over
     * (levels), its rise above its plinth and its frequency.
     */
    record Fit(float x, float y, float radius, int base, float ring, float apex, int frequency, float podium) { }


    /** A lone hex of the design, {@code levels} high: palette thumbnails and previews. */
    static Layout layout(String asset, int levels) {
        Design design = design(asset);
        int height = Math.max(1, levels);
        Float[] closed = { 0f, 0f, 0f, 0f, 0f, 0f };
        Coords lone = new Coords(0, 0);
        var fits = fits(List.of(new Member(lone, 0, height, false)));
        var none = java.util.Collections.nCopies(fits.size(), List.<Float>of());
        var domes = domes(fits, lone, 0, none, java.util.Collections.nCopies(fits.size(), List.<Wing>of()), pierFeet(fits, 0, List.of(), List.of()));
        return new Layout(design, PLINTH, List.of(closed), domes,
              share(domes.getFirst(), fittings(design, domes.getFirst(), false), hex()), false, List.of(), List.of(), points(hex()));
    }

    static Layout layout(BoardScene scene, BoardScene.Tile tile, BoardScene.Feature feature) {
        Design design = design(feature.asset());
        int levels = Math.max(1, Math.round(feature.height()));
        Float[] connected = connections(scene, tile, feature.asset(), levels);
        var building = Building.of(scene, tile, feature.asset());
        var fits = building.fits;
        var routed = building.routed;
        float plinth = plinth(fits, routed, tile);
        var tunnels = building.tunnels(scene, tile);
        var corridorGates = routed.contains(tile.coords()) ? gates(scene, tile, connected) : List.<Gate>of();
        if (annex(fits, tile.coords())) {
            // An annex: part of a wing or a corridor, else a block at its own height.
            float top = levels * LEVEL, apron = Math.min(top, plinth);
            boolean block = tunnels.isEmpty() && !building.winged.containsKey(tile.coords());
            for (int direction = 0; direction < 6; direction++) {
                connected[direction] = Math.min(connected[direction], apron);
                // A block opens only towards another block: the hexes under the domes and the wings draw no wall to meet.
                var neighbor = scene.neighbor(tile, direction);
                if (block && connected[direction] > 0 && (!annex(fits, neighbor.coords())
                      || building.winged.containsKey(neighbor.coords()))) {
                    connected[direction] = 0f;
                }
            }
            var domes = block ? List.<Dome>of() : building.domes(tile);
            var gear = airlocks(equipment(), scene, tile, block ? 0 : apron, connected, List.of(), true, block);
            gear.addAll(clearOfObjects(tile, fittings(building, design, tile, domes, tunnels)));
            return new Layout(design, top, List.of(connected), domes, gear, true, tunnels, corridorGates, points(building.ground(tile)));
        }
        plinth(connected, plinth);
        var domes = building.domes(tile);
        var gear = airlocks(equipment(), scene, tile, plinth, connected, domes, false, false);
        gear.addAll(clearOfObjects(tile, fittings(building, design, tile, domes, tunnels)));
        return new Layout(design, plinth, List.of(connected), domes, gear, false, tunnels, corridorGates, points(building.ground(tile)));
    }

    /**
     * How high {@code tile}, {@code levels} high, connects towards each direction (model units): to the lower of the two
     * tops; 0, a facade, towards a hex that does not connect back, holds no part of the same design or stands wholly
     * above or below it.
     */
    private static Float[] connections(BoardScene scene, BoardScene.Tile tile, String asset, int levels) {
        return connections(scene, tile, asset, levels, null);
    }

    /** Authored exits authorize the spans; clipping an authorized span across its own group must not add a wall. */
    private static Float[] connections(BoardScene scene, BoardScene.Tile tile, String asset, int levels, Set<Coords> geometryGroup) {
        Float[] result = new Float[6];
        for (int direction = 0; direction < 6; direction++) {
            // A hexside without a structure beyond keeps its facade: a dangling exit (a collapsed neighbour) shows no void.
            var neighbor = scene.neighbor(tile, direction);
            boolean joined = (geometryGroup == null
                  ? (tile.cover().exits() & 1 << direction) != 0 && ConnectedKit.back(scene, tile, direction)
                  : neighbor != null && geometryGroup.contains(neighbor.coords()))
                  && neighbor.features().stream().anyMatch(feature -> feature.asset().equals(asset));
            // Up to the lower top where the two vertical spans overlap, the same seen from either side; else a facade.
            int top = joined ? Math.min(levels, neighbor.elevation() - tile.elevation() + Math.max(1, neighbor.cover().height()))
                  : 0;
            boolean overlap = joined && Math.max(tile.elevation(), neighbor.elevation())
                  < Math.min(tile.elevation() + levels, neighbor.elevation() + Math.max(1, neighbor.cover().height()));
            result[direction] = overlap ? top * LEVEL : 0f;
        }
        return result;
    }

    /** {@code connected} for a hex under the domes, in place: its plinth joins its neighbours', annexes' too, at its height. */
    private static void plinth(Float[] connected, float plinth) {
        for (int direction = 0; direction < 6; direction++) {
            if (connected[direction] > 0) { connected[direction] = plinth; }
        }
    }

    private static float plinth(List<Fit> fits, Set<Coords> routed, BoardScene.Tile tile) {
        int nearest = nearest(fits, tile.coords());
        int base = nearest < 0 || routed.contains(tile.coords()) ? tile.elevation() : Math.max(tile.elevation(), fits.get(nearest).base());
        return PLINTH + (base - tile.elevation()) * LEVEL;
    }

    /** The domes of {@code fits} relative to this hex's centre and ground elevation. */
    private static List<Dome> domes(List<Fit> fits, Coords at, int ground, List<List<Float>> entrances,
          List<List<Wing>> wings, List<List<Float>> pierFeet) {
        List<Dome> result = new ArrayList<>();
        for (int index = 0; index < fits.size(); index++) {
            var fit = fits.get(index);
            float shift = (fit.base() - ground) * LEVEL;
            result.add(new Dome(fit.x() - HexTile.centerX(at, WIDTH), fit.y() - HexTile.centerY(at, HEIGHT), fit.radius(),
                  PLINTH + shift, fit.ring() + shift, fit.apex() + shift, fit.frequency(), fit.podium(),
                  entrances.get(index), wings.get(index), pierFeet.get(index),
                  Math.round(fit.x()) * 73_856_093L ^ Math.round(fit.y()) * 19_349_663L));
        }
        return result;
    }

    /** Where each dome's twelve piers stand: on its plinth, or on the corridor roof beneath them. */
    private static List<List<Float>> pierFeet(List<Fit> fits, int ground, List<Span> spans, List<Member> members) {
        List<List<Float>> result = new ArrayList<>();
        for (Fit fit : fits) {
            float shift = (fit.base() - ground) * LEVEL;
            List<Float> pierFeet = new ArrayList<>();
            for (int pier = 0; pier < 12; pier++) {
                double angle = BAY * (pier + .5);
                float x = fit.x() + (fit.podium() + PIER_DEPTH + 1) * (float) Math.cos(angle);
                float y = fit.y() + (fit.podium() + PIER_DEPTH + 1) * (float) Math.sin(angle);
                float floor = PLINTH + shift;
                for (Span span : spans) {
                    if (!span.footprint().contains(x, y)) { continue; }
                    float roof = span.top() - ground * LEVEL;
                    for (Member member : members) {
                        Point centre = centre(member.coords());
                        if (!member.ghost() && inside(hex(), x - centre.x(), y - centre.y())) {
                            roof = Math.min(roof, (member.top() - ground) * LEVEL);
                        }
                    }
                    floor = Math.max(floor, Math.min(fit.ring() + shift, roof));
                }
                pierFeet.add(floor);
            }
            result.add(pierFeet);
        }
        return result;
    }

    /** Whether every one of a domed building's podiums leaves the middle of this hex its room: an annex. */
    static boolean annex(List<Fit> fits, Coords at) {
        Point centre = centre(at);
        return fits.stream().allMatch(fit -> beside(fit.x(), fit.y(), fit.podium(), centre));
    }

    private static boolean beside(float x, float y, float podium, Point middle) {
        return podium(middle.x() - x, middle.y() - y) > podium + (UNIT_ROOM - 1) / CORNER;
    }

    /**
     * The annexes that form their domes' wings ({@link Wing}), by the dome each belongs to, its nearest: beside a hex
     * under that dome, no higher than its podium, and either joined to nothing else or to another such annex of the same
     * dome. A higher annex and a chain of hexes leading away stay corridors.
     */
    private static Map<Coords, Integer> winged(List<Member> group, List<Fit> fits) {
        Map<Coords, Member> members = new HashMap<>();
        group.forEach(member -> members.put(member.coords(), member));
        Map<Coords, Integer> beside = new LinkedHashMap<>();
        for (Member member : group) {
            if (fits.isEmpty() || member.ghost() || !annex(fits, member.coords())) { continue; }
            int dome = nearest(fits, member.coords());
            Fit fit = fits.get(dome);
            if (member.top() > fit.base() && (member.top() - fit.base()) * LEVEL <= fit.ring() + EPSILON && linked(member, members).stream().anyMatch(next ->
                  !annex(fits, next.coords()) && nearest(fits, next.coords()) == dome)) { beside.put(member.coords(), dome); }
        }
        Map<Coords, Integer> result = new LinkedHashMap<>();
        beside.forEach((at, dome) -> {
            var linked = linked(members.get(at), members);
            if (linked.stream().anyMatch(next -> dome.equals(beside.get(next.coords())))
                  || linked.stream().allMatch(next -> !annex(fits, next.coords()) && nearest(fits, next.coords()) == dome)) {
                result.put(at, dome);
            }
        });
        return result;
    }

    /**
     * A hex's own ground and, of the open hexes beside it, what lies nearest to it: every point a building stands on or
     * over is one hex's.
     */
    private static List<float[]> ground(Member member, Map<Coords, Member> members) {
        List<float[]> result = grown(hex(), HEIGHT);
        Point middle = centre(member.coords());
        for (int direction = 0; direction < 6; direction++) {
            Coords beyond = member.coords().translated(direction);
            boolean over = member.open(direction) && !members.containsKey(beyond);
            float[] side = side(direction);
            result = clip(result, side[0], side[1], over ? 2 * side[2] + WING_OVER : side[2], false);
            for (int around = 0; over && around < 6; around++) {
                // Another hex of the building reaches over the same one: half way.
                Member other = members.get(beyond.translated(around));
                if (other == null || other.coords().distance(member.coords()) != 2 || !other.open((around + 3) % 6)) { continue; }
                Point at = centre(other.coords());
                float dx = at.x() - middle.x(), dy = at.y() - middle.y(), apart = (float) Math.hypot(dx, dy);
                result = clip(result, dx / apart, dy / apart, apart / 2, false);
            }
        }
        // A cut through a corner leaves a second one beside it.
        for (int at = result.size() - 1; at >= 0; at--) {
            float[] a = result.get(at), b = result.get((at + 1) % result.size());
            if (Math.hypot(a[0] - b[0], a[1] - b[1]) < .01) { result.remove(at); }
        }
        return result;
    }

    /** The standing hexes joined to {@code member} whose heights overlap its own. */
    private static List<Member> linked(Member member, Map<Coords, Member> members) {
        List<Member> result = new ArrayList<>();
        for (int direction = 0; direction < 6; direction++) {
            Member next = members.get(member.coords().translated(direction));
            if (joined(member, next) && !next.ghost() && Math.min(member.top(), next.top()) > Math.max(member.elevation(), next.elevation())) {
                result.add(next);
            }
        }
        return result;
    }

    /** A wing before its podium and higher parts are cut from it, in board space. */
    private record Part(int dome, Area area, int top, List<Point> middles, Point facing) { }

    /**
     * Each dome's {@link Wing}s: along every run of its hexes a part for each height, over the hexes that reach it, a
     * tower where one hex alone does; each part less the podiums and the higher parts.
     */
    private static List<List<Wing>> wings(List<Member> group, List<Fit> fits, Map<Coords, Integer> winged) {
        List<List<Wing>> result = new ArrayList<>();
        fits.forEach(fit -> result.add(new ArrayList<>()));
        if (winged.isEmpty()) { return result; }
        Map<Coords, Member> members = new HashMap<>();
        group.forEach(member -> members.put(member.coords(), member));
        List<Part> parts = new ArrayList<>();
        for (var run : runs(winged.keySet().stream().map(members::get).toList(), members, winged)) {
            int dome = winged.get(run.getFirst().coords());
            for (int top : new TreeSet<>(run.stream().map(Member::top).toList())) {
                for (var tier : runs(run.stream().filter(member -> member.top() >= top).toList(), members, winged)) {
                    var middles = tier.stream().filter(member -> member.top() == top).map(member -> centre(member.coords())).toList();
                    if (middles.isEmpty()) { continue; }
                    boolean tower = tier.size() == 1;
                    Point facing = tower ? facing(tier.getFirst(), fits.get(dome), members) : null;
                    Area area = tower ? tower(tier.getFirst(), run, fits.get(dome), members)
                          : deck(tier, top, fits.get(dome), members);
                    parts.add(new Part(dome, area, top, middles, facing));
                }
            }
        }
        // The highest first: each takes its ground from the ones below.
        parts.sort(Comparator.comparingInt((Part part) -> -part.top()));
        List<Bulk> solid = new ArrayList<>();
        Area taken = union(fits.stream().map(fit -> area(podiumOutline(fit))).toList());
        for (Fit fit : fits) { solid.add(new Bulk(podiumOutline(fit), fit.base() * LEVEL + fit.ring())); }
        List<Part> placed = new ArrayList<>();
        List<List<float[]>> outlines = new ArrayList<>();
        for (Part part : parts) {
            Area area = new Area(part.area());
            area.subtract(taken);
            taken.add(part.area());
            Point middle = new Point(fits.get(part.dome()).x(), fits.get(part.dome()).y());
            for (var outline : solidOutlines(area, middle)) {
                placed.add(part);
                outlines.add(outline);
                solid.add(new Bulk(outline, part.top() * LEVEL));
            }
        }
        for (int at = 0; at < placed.size(); at++) {
            Part part = placed.get(at);
            Fit fit = fits.get(part.dome());
            float foot = fit.base() * LEVEL + PLINTH, top = part.top() * LEVEL;
            var own = solid.get(fits.size() + at);
            var outline = split(outlines.get(at), solid, own);
            List<Float> feet = new ArrayList<>();
            for (int edge = 0; edge < outline.size(); edge++) {
                float[] a = outline.get(edge), b = outline.get((edge + 1) % outline.size());
                float length = (float) Math.hypot(b[0] - a[0], b[1] - a[1]);
                float x = (a[0] + b[0]) / 2 + (b[1] - a[1]) / length * .4f, y = (a[1] + b[1]) / 2 - (b[0] - a[0]) / length * .4f;
                float beyond = foot;
                for (Bulk other : solid) { if (other != own && area(other.outline()).contains(x, y)) { beyond = Math.max(beyond, other.top()); } }
                feet.add(Math.min(beyond, top) - foot);
            }
            result.get(part.dome()).add(new Wing(outline.stream().map(p -> new Point(p[0] - fit.x(), p[1] - fit.y())).toList(), feet,
                  top - foot, part.middles().stream().map(p -> new Point(p.x() - fit.x(), p.y() - fit.y())).toList(), part.facing()));
        }
        return result;
    }

    /** The joined runs of {@code hexes} that belong to one dome. */
    private static List<List<Member>> runs(List<Member> hexes, Map<Coords, Member> members, Map<Coords, Integer> winged) {
        Map<Coords, Member> left = new LinkedHashMap<>();
        hexes.forEach(member -> left.put(member.coords(), member));
        List<List<Member>> result = new ArrayList<>();
        while (!left.isEmpty()) {
            Member first = left.values().iterator().next();
            List<Member> run = new ArrayList<>();
            var open = new ArrayDeque<>(List.of(left.remove(first.coords())));
            while (!open.isEmpty()) {
                Member at = open.remove();
                run.add(at);
                for (Member next : linked(at, members)) {
                    if (winged.get(first.coords()).equals(winged.get(next.coords())) && left.remove(next.coords()) != null) { open.add(next); }
                }
            }
            result.add(run);
        }
        return result;
    }

    /**
     * The way a hex's tower faces: square to the free hexside nearest the way out from the dome, where it still reaches
     * the podium so, else straight out from the dome.
     */
    private static Point facing(Member member, Fit fit, Map<Coords, Member> members) {
        Point at = centre(member.coords());
        float dx = at.x() - fit.x(), dy = at.y() - fit.y(), apart = (float) Math.hypot(dx, dy);
        var linked = linked(member, members);
        Point best = new Point(dx / apart, dy / apart);
        float most = 0;
        for (int direction = 0; direction < 6; direction++) {
            float[] side = side(direction);
            float along = side[0] * dx + side[1] * dy;
            if (linked.contains(members.get(member.coords().translated(direction))) || along <= most
                  || Math.abs(side[0] * dy - side[1] * dx) + towerHalf(fit, BASTION_HALF) > fit.podium() * .92f) { continue; }
            most = along;
            best = new Point(side[0], side[1]);
        }
        return best;
    }

    private static float towerHalf(Fit fit, float half) { return Math.min(half, fit.podium() * TOWER_SHARE); }

    /** Whether a wing may stand out over the hex towards {@code direction}: open, and no road arrives from it. */
    private static boolean over(Member member, int direction) { return member.open(direction) && (member.roads() & 1 << direction) == 0; }

    /**
     * A tower over a hex of {@code run}, from under the dome out past the hex's edge or to it, its front corners cut: a
     * broad bastion at the run's end.
     */
    private static Area tower(Member member, List<Member> run, Fit fit, Map<Coords, Member> members) {
        Point at = centre(member.coords()), facing = facing(member, fit, members);
        boolean bastion = linked(member, members).stream().filter(run::contains).count() == 1;
        float ux = facing.x(), uy = facing.y(), half = towerHalf(fit, bastion ? BASTION_HALF : TOWER_HALF);
        float back = (at.x() - fit.x()) * ux + (at.y() - fit.y()) * uy, front = HEIGHT / 2 - SETBACK;
        for (int direction = 0; direction < 6; direction++) {
            float[] side = side(direction);
            if (side[0] * ux + side[1] * uy > .9f && over(member, direction)) { front = HEIGHT / 2 + WING_OVER - 2; }
        }
        float left = half, right = half;
        if (bastion) {
            // Broader away from the run, for its turret (#wingFittings).
            if (ux * (at.y() - fit.y()) - uy * (at.x() - fit.x()) > 0) { left += WING_OVER; } else { right += WING_OVER; }
        }
        List<float[]> outline = new ArrayList<>(6);
        for (float[] corner : new float[][] { { -back, -right }, { front - TOWER_CUT, -right }, { front, TOWER_CUT - right },
              { front, left - TOWER_CUT }, { front - TOWER_CUT, left }, { -back, left } }) {
            outline.add(new float[] { at.x() + ux * corner[0] - uy * corner[1], at.y() + uy * corner[0] + ux * corner[1] });
        }
        Area result = area(outline);
        result.intersect(land(List.of(member), members));
        return result;
    }

    /** The ground of these hexes and those joined to them, over their open hexsides and its walls' setback inside the others. */
    private static Area land(List<Member> hexes, Map<Coords, Member> members) {
        Map<Coords, Member> all = new LinkedHashMap<>();
        for (Member member : hexes) {
            all.put(member.coords(), member);
            linked(member, members).forEach(next -> all.put(next.coords(), next));
        }
        List<Area> parts = new ArrayList<>();
        for (Member member : all.values()) {
            var linked = linked(member, members);
            List<float[]> hex = grown(hex(), WING_OVER);
            for (int direction = 0; direction < 6; direction++) {
                float[] side = side(direction);
                // A hair over the shared hexsides, so that the hexes join without a seam.
                float out = linked.contains(members.get(member.coords().translated(direction))) || !hexes.contains(member) ? .05f
                      : over(member, direction) ? WING_OVER : -SETBACK;
                hex = clip(hex, side[0], side[1], side[2] + out, false);
            }
            Point at = centre(member.coords());
            parts.add(area(hex.stream().map(p -> new float[] { p[0] + at.x(), p[1] + at.y() }).toList()));
        }
        return union(parts);
    }

    /**
     * A deck at {@code level} over a run of hexes round a dome: straight from hexside to hexside across each and on into
     * the towers that stand through it. It ends square past its end hexes ({@link #end}); where a tower or another part
     * follows there, it takes a tower's shape.
     */
    private static Area deck(List<Member> run, int level, Fit fit, Map<Coords, Member> members) {
        // Counter-clockwise round the dome from the widest gap.
        Map<Member, Double> angles = new HashMap<>();
        for (Member member : run) {
            Point at = centre(member.coords());
            angles.put(member, Math.atan2(at.y() - fit.y(), at.x() - fit.x()));
        }
        List<Member> order = new ArrayList<>(run);
        order.sort(Comparator.comparingDouble(angles::get));
        double widest = -1;
        int start = 0;
        for (int at = 0; at < order.size(); at++) {
            double gap = angles.get(order.get(at)) - angles.get(order.get((at + order.size() - 1) % order.size()));
            if (at == 0) { gap += 2 * Math.PI; }
            if (gap > widest) { widest = gap; start = at; }
        }
        java.util.Collections.rotate(order, -start);
        boolean closed = widest < Math.PI && linked(order.getLast(), members).contains(order.getFirst());
        List<float[]> points = new ArrayList<>();
        List<Integer> towers = new ArrayList<>();
        for (int at = closed ? 0 : 1; at < order.size(); at++) {
            Member before = order.get((at + order.size() - 1) % order.size()), member = order.get(at);
            points.add(outer(before, member, fit));
            if (at == order.size() - 1 && !closed) { continue; }
            if (member.top() > level) { towers.add(points.size() - 1); continue; }
            // A hex the run turns at reaches out to its own middle's front.
            float[] next = outer(member, order.get((at + 1) % order.size()), fit);
            Point middle = centre(member.coords());
            float[] in = points.getLast();
            if (Math.hypot(next[0] - in[0], next[1] - in[1]) > WIDTH * .93f) {
                for (int corner = 0; corner < 6; corner++) {
                    float x = HexTile.cornerOffsetX(corner, WIDTH) * .62f, y = HexTile.cornerOffsetY(corner, HEIGHT) * .62f;
                    if ((next[0] - in[0]) * (middle.y() + y - in[1]) - (next[1] - in[1]) * (middle.x() + x - in[0]) < -EPSILON * WIDTH
                          && Math.abs((next[0] - in[0]) * x + (next[1] - in[1]) * y) < WIDTH * WIDTH * .45f) {
                        points.add(new float[] { middle.x() + x, middle.y() + y });
                    }
                }
            }
        }
        // The lines on both sides of a tower run straight on until they meet under it.
        for (int in : towers) {
            int out = (in + 1) % points.size(), before = in - 1, after = in + 2;
            if (closed) { before = Math.floorMod(before, points.size()); after %= points.size(); }
            if (before < 0 || after >= points.size()) { continue; }
            float[] corner = meet(shifted(points.get(before), points.get(in), 0), shifted(points.get(after), points.get(out), 0));
            if (Math.hypot(corner[0] - points.get(in)[0], corner[1] - points.get(in)[1]) < WIDTH * .7f) { points.set(in, corner); points.set(out, corner); }
        }
        List<Area> parts = new ArrayList<>();
        if (!closed) {
            float[] first = points.getFirst(), last = points.getLast();
            float[] back = points.size() > 1 ? points.get(1) : new float[] { first[0] - (first[1] - fit.y()), first[1] + first[0] - fit.x() };
            float[] on = points.size() > 1 ? points.get(points.size() - 2) : new float[] { last[0] + last[1] - fit.y(), last[1] - (last[0] - fit.x()) };
            boolean bare = bare(order.getFirst(), level, run, fit, members), bareLast = bare(order.getLast(), level, run, fit, members);
            points.addAll(0, bare ? end(back, first, fit, order.getFirst()).reversed() : List.of(beyond(back, first, fit, order.getFirst())));
            points.addAll(bareLast ? end(on, last, fit, order.getLast()) : List.of(beyond(on, last, fit, order.getLast())));
            points.add(new float[] { fit.x(), fit.y() });
            if (!bare) { parts.add(tower(order.getFirst(), run, fit, members)); }
            if (!bareLast) { parts.add(tower(order.getLast(), run, fit, members)); }
        }
        parts.add(area(points));
        Area result = union(parts);
        result.intersect(land(run, members));
        return result;
    }

    /** Whether a deck's end hex is its own roof and nothing but the deck and its dome joins it. */
    private static boolean bare(Member member, int level, List<Member> run, Fit fit, Map<Coords, Member> members) {
        return member.top() == level && linked(member, members).stream().allMatch(next -> run.contains(next) || !annex(List.of(fit), next.coords()));
    }

    /** Where the line from {@code from} through {@code to} passes an end hex's middle, seen from the dome's centre. */
    private static float[] beyond(float[] from, float[] to, Fit fit, Member member) {
        Point middle = centre(member.coords());
        return meet(shifted(from, to, 0), new float[] { fit.x(), fit.y(), middle.x() - fit.x(), middle.y() - fit.y() });
    }

    /**
     * How a deck's outer line from {@code from} through {@code to} ends at a hex nothing follows: its corner cut, then
     * along one of the twelve ways the podium's sides lie, half-way between out and on round the dome, past the hex and in
     * to the podium.
     */
    private static List<float[]> end(float[] from, float[] to, Fit fit, Member member) {
        Point middle = centre(member.coords());
        float mx = middle.x() - fit.x(), my = middle.y() - fit.y();
        float turn = -Math.signum(mx * (to[1] - fit.y()) - my * (to[0] - fit.x()));
        long way = Math.round((Math.atan2(my, mx) + turn * Math.PI / 4) / BAY);
        float nx = (float) Math.cos(way * BAY), ny = (float) Math.sin(way * BAY), tx = turn * -ny, ty = turn * nx;
        // Through two of the hex's corners, or along its side.
        float out = Math.floorMod(way, 2) == 0 ? WIDTH / 4 : HEIGHT / 2;
        float[] corner = meet(shifted(from, to, 0), new float[] { middle.x() + nx * out, middle.y() + ny * out, tx, ty });
        float dx = to[0] - from[0], dy = to[1] - from[1], length = (float) Math.hypot(dx, dy);
        float past = 0;
        for (int at = 0; at < 6; at++) {
            past = Math.max(past, (HexTile.cornerX(member.coords(), at, WIDTH) - corner[0]) * tx + (HexTile.cornerY(member.coords(), at, HEIGHT) - corner[1]) * ty);
        }
        for (float in = past; in < past + HEIGHT / 2; in++) {
            if (podium(corner[0] + tx * in - fit.x(), corner[1] + ty * in - fit.y()) < fit.podium()) { past = in + 2; break; }
        }
        return List.of(new float[] { corner[0] - dx / length * TOWER_CUT, corner[1] - dy / length * TOWER_CUT },
              new float[] { corner[0] + tx * TOWER_CUT, corner[1] + ty * TOWER_CUT }, new float[] { corner[0] + tx * past, corner[1] + ty * past });
    }

    /** The corner two neighbouring hexes share away from the dome, over the hex beyond it or drawn in by the walls' setback. */
    private static float[] outer(Member first, Member second, Fit fit) {
        float[] result = null;
        double most = 0;
        for (int corner = 0; corner < 6; corner++) {
            float x = HexTile.cornerX(first.coords(), corner, WIDTH), y = HexTile.cornerY(first.coords(), corner, HEIGHT);
            Point other = centre(second.coords());
            double from = Math.hypot(x - fit.x(), y - fit.y());
            if (Math.hypot(x - other.x(), y - other.y()) > WIDTH * .51f || from <= most) { continue; }
            most = from;
            boolean over = false;
            for (int direction = 0; direction < 6; direction++) {
                Coords beyond = first.coords().translated(direction);
                Point third = centre(beyond);
                if (beyond.distance(second.coords()) == 1 && Math.hypot(x - third.x(), y - third.y()) < WIDTH * .51f) {
                    over = over(first, direction) && over(second, second.coords().direction(beyond));
                }
            }
            float scale = 1 + (over ? WING_OVER - 1 : -SETBACK - .6f) / (float) from;
            result = new float[] { fit.x() + (x - fit.x()) * scale, fit.y() + (y - fit.y()) * scale };
        }
        return result;
    }

    /** The outer contours of {@code area}, slivers left out; one with a hole, a closed ring, cut in two at {@code middle}. */
    private static List<List<float[]>> solidOutlines(Area area, Point middle) {
        List<List<float[]>> result = new ArrayList<>();
        for (Area part : area.isSingular() ? List.of(area) : halves(area, middle)) {
            for (var outline : outlines(part)) {
                smooth(outline);
                float size = 0;
                for (int i = 0; i < outline.size(); i++) {
                    float[] a = outline.get(i), b = outline.get((i + 1) % outline.size());
                    size += (a[0] - middle.x()) * (b[1] - middle.y()) - (b[0] - middle.x()) * (a[1] - middle.y());
                }
                if (Math.abs(size) > 2 * 60) { result.add(counterClockwise(outline)); }
            }
        }
        return result;
    }

    /** Takes out an outline's notches at hexes' corners, less than half a unit deep. */
    private static void smooth(List<float[]> outline) {
        for (int at = 0; at < outline.size() && outline.size() > 3; at++) {
            float[] a = outline.get((at + outline.size() - 1) % outline.size()), p = outline.get(at), b = outline.get((at + 1) % outline.size());
            if (Line2D.ptSegDist(a[0], a[1], b[0], b[1], p[0], p[1]) < .5) { outline.remove(at); at = -1; }
        }
    }

    /** Separate areas as they are; one with a hole in two halves. */
    private static List<Area> halves(Area area, Point middle) {
        var outlines = boundaries(area);
        boolean hole = outlines.stream().anyMatch(outline -> counterClockwise(outline) != outline);
        if (!hole) { return List.of(area); }
        List<Area> result = new ArrayList<>();
        for (int side = 0; side < 2; side++) {
            Area half = new Area(new java.awt.geom.Rectangle2D.Double(middle.x() - (side == 0 ? 1e4 : 0), middle.y() - 1e4, 1e4, 2e4));
            half.intersect(area);
            result.add(half);
        }
        return result;
    }

    /** An outline with a corner wherever another part's meets it, so each edge has one height beyond it. */
    private static List<float[]> split(List<float[]> outline, List<Bulk> solid, Bulk own) {
        List<float[]> result = new ArrayList<>();
        for (int edge = 0; edge < outline.size(); edge++) {
            float[] a = outline.get(edge), b = outline.get((edge + 1) % outline.size());
            float dx = b[0] - a[0], dy = b[1] - a[1], length = (float) Math.hypot(dx, dy);
            TreeSet<Float> cuts = new TreeSet<>();
            for (Bulk other : solid) {
                if (other == own) { continue; }
                for (float[] p : other.outline()) {
                    float along = ((p[0] - a[0]) * dx + (p[1] - a[1]) * dy) / length;
                    if (along > .5f && along < length - .5f && Math.abs((p[0] - a[0]) * dy - (p[1] - a[1]) * dx) / length < .05f) { cuts.add(along); }
                }
            }
            result.add(a);
            float last = 0;
            for (float along : cuts) {
                if (along - last > .5f) { result.add(new float[] { a[0] + dx * along / length, a[1] + dy * along / length }); last = along; }
            }
        }
        return result;
    }

    /** The annexes joined to anything that are no wings ({@link #winged}) form a corridor network. */
    private static Set<Coords> routed(BoardScene scene, List<Member> group, List<Fit> fits, Set<Coords> winged, String asset) {
        Set<Coords> result = new java.util.HashSet<>();
        for (Member member : group) {
            if (member.ghost() || !annex(fits, member.coords()) || winged.contains(member.coords())) { continue; }
            var tile = scene.tile(member.coords());
            var reach = connections(scene, tile, asset, Math.max(1, tile.cover().height()));
            int count = 0;
            for (int direction = 0; direction < 6; direction++) {
                if (reach[direction] > 0) { count++; }
                var next = scene.neighbor(tile, direction);
                if (reach[direction] > 0 && annex(fits, next.coords())) {
                    result.add(member.coords());
                    if (!winged.contains(next.coords())) { result.add(next.coords()); }
                }
            }
            if (count > 0) { result.add(member.coords()); }
        }
        return result;
    }

    /** The closest dome whose podium or wing reaches this hex, or -1 for a corridor hex outside them all. */
    private static int domeAt(List<Fit> fits, Map<Coords, Integer> winged, Coords at) {
        return winged.containsKey(at) ? winged.get(at) : annex(fits, at) ? -1 : nearest(fits, at);
    }

    private static int nearest(List<Fit> fits, Coords at) {
        Point centre = centre(at);
        int best = -1; double distance = Double.POSITIVE_INFINITY;
        for (int index = 0; index < fits.size(); index++) {
            Fit fit = fits.get(index);
            double from = Math.hypot(centre.x() - fit.x(), centre.y() - fit.y()) - fit.podium();
            if (from < distance) { best = index; distance = from; }
        }
        return best;
    }

    private static Point centre(Coords at) { return new Point(HexTile.centerX(at, WIDTH), HexTile.centerY(at, HEIGHT)); }

    /** Routes follow the authored sides, with one span per edge and one terminal cap at a dead end. */
    private static List<Link> links(BoardScene scene, List<Member> group, List<Fit> fits, Map<Coords, Integer> winged,
          Set<Coords> routed, String asset) {
        List<Link> result = new ArrayList<>();
        for (Member member : group.stream().sorted(Comparator.comparingInt((Member m) -> m.coords().getX())
              .thenComparingInt(m -> m.coords().getY())).toList()) {
            if (member.ghost()) { continue; }
            var tile = scene.tile(member.coords());
            var reach = connections(scene, tile, asset, Math.max(1, tile.cover().height()));
            Point point = centre(member.coords());
            int own = domeAt(fits, winged, member.coords()), count = 0, last = 0;
            for (int direction = 0; direction < 6; direction++) {
                if (reach[direction] <= 0) { continue; }
                count++; last = direction;
                Coords next = member.coords().translated(direction);
                if (next.getX() < member.coords().getX() || next.getX() == member.coords().getX()
                      && next.getY() < member.coords().getY()) { continue; }
                int other = domeAt(fits, winged, next);
                if (!routed.contains(member.coords()) && !routed.contains(next) && (own < 0 || other < 0 || own == other)) { continue; }
                Point end = centre(next);
                Point from = own < 0 ? point : other < 0 ? dock(fits.get(own), point, end) : new Point(fits.get(own).x(), fits.get(own).y());
                Point to = other < 0 ? end : own < 0 ? dock(fits.get(other), end, point) : new Point(fits.get(other).x(), fits.get(other).y());
                var neighbour = scene.tile(next);
                float top = Math.min(member.top(), neighbour.elevation() + Math.max(1, neighbour.cover().height())) * LEVEL;
                result.add(new Link(from, to, own, other, top));
            }
            if (routed.contains(member.coords())) {
                if (count != 1) {
                    result.add(new Link(point, point, -1, -1, member.top() * LEVEL));
                } else {
                    // A dead end is flat; the tip of a hub would poke through its wall.
                    Point next = centre(member.coords().translated(last));
                    float dx = point.x() - next.x(), dy = point.y() - next.y(), length = (float) Math.hypot(dx, dy);
                    result.add(new Link(point, new Point(point.x() + dx / length * DEAD_END,
                          point.y() + dy / length * DEAD_END), -1, -1, member.top() * LEVEL));
                }
            }
        }
        return List.copyOf(result);
    }

    /** Extend the whole corridor width into the podium before fitting its end to the podium's actual wall. */
    private static Point dock(Fit fit, Point inside, Point outside) {
        float dx = inside.x() - outside.x(), dy = inside.y() - outside.y(), length = (float) Math.hypot(dx, dy);
        if (length > EPSILON) {
            dx /= length; dy /= length;
            float x = outside.x() - fit.x(), y = outside.y() - fit.y(), along = x * dx + y * dy;
            float across = Math.abs(x * dy - y * dx);
            // A centreline hitting the ring is insufficient: both sides of the passage must reach it too.
            if (along < 0 && across + MODULE_HALF < fit.podium() * CORNER - EPSILON) {
                return new Point(outside.x() - dx * along, outside.y() - dy * along);
            }
        }
        return new Point(fit.x(), fit.y());
    }

    /** Open shared cuts only up to the roof drawn on the other side, which may be below that hex's dome. */
    private static List<Tunnel> tunnels(BoardScene scene, BoardScene.Tile tile, Building building) {
        List<Tunnel> result = new ArrayList<>();
        List<Cap> caps = new ArrayList<>();
        Point origin = centre(tile.coords());
        float foot = building.foot(tile);
        var shares = building.shares(scene, tile);
        for (int at = 0; at < shares.size(); at++) {
            Share own = shares.get(at);
            Corridor corridor = own.corridor();
            var tier = building.roof(scene, tile, corridor.top());
            var corners = building.facades(scene, tile).get(at);
            for (Corner corner : corners.supports()) { caps.addAll(supportCaps(corner, corridor.top() - BEVEL_RISE)); }
            Point axis = tier.axis(own.facade());
            Map<Chamfer, Point> lowerAxes = new HashMap<>();
            for (Chamfer cut : corners.chamfers()) {
                if (cut.bottom() <= EPSILON) { continue; }
                var lower = building.roof(scene, tile, cut.bottom());
                Area patch = cut.removed().createTransformedArea(AffineTransform.getTranslateInstance(origin.x(), origin.y()));
                lowerAxes.put(cut, lower.axis(patch));
            }
            result.add(new Tunnel(corridor.outline(), own.openings(), Math.min(foot, corridor.top() - 3), corridor.top(), origin,
                  corners.supports(), corners.chamfers(), axis, lowerAxes));
        }
        if (result.isEmpty()) { return List.of(); }
        // A complete support belongs to one hex, but its cap can overhang another share or touch its lower roof.
        // Recover those neighbours through the same support derivation, once per share, reusing all roof tiers.
        Area share = area(grown(hex(), 1));
        var reach = connections(scene, tile, building.asset, Math.max(1, tile.cover().height()), building.members);
        for (int direction = 0; direction < 6; direction++) {
            if (reach[direction] <= 0) { continue; }
            var neighbour = scene.neighbor(tile, direction);
            Point otherOrigin = centre(neighbour.coords());
            float dx = otherOrigin.x() - origin.x(), dy = otherOrigin.y() - origin.y();
            float dz = (neighbour.elevation() - tile.elevation()) * LEVEL;
            var others = building.shares(scene, neighbour);
            for (int at = 0; at < others.size(); at++) {
                Corridor corridor = others.get(at).corridor();
                for (Corner corner : building.facades(scene, neighbour).get(at).supports()) {
                    for (Cap cap : supportCaps(corner, corridor.top() - BEVEL_RISE)) {
                        var outline = cap.outline().stream().map(p -> new Point(p.x() + dx, p.y() + dy)).toList();
                        Area overlap = area(coordinates(outline)); overlap.intersect(share);
                        if (overlap.isEmpty()) { continue; }
                        caps.add(new Cap(outline, cap.bottom() + dz, cap.top() + dz,
                              cap.profile().stream().map(p -> new Point(p.x() + dx, p.y() + dy)).toList()));
                    }
                }
            }
        }
        var nearby = List.copyOf(caps);
        return result.stream().map(tunnel -> tunnel.withCaps(nearby)).toList();
    }

    private static List<Float> openings(BoardScene scene, BoardScene.Tile tile, Corridor corridor, Building building,
          Float[] reach) {
        List<Float> result = new ArrayList<>();
        Point origin = centre(tile.coords());
        for (int edge = 0; edge < corridor.outline().size(); edge++) {
            Point a = corridor.outline().get(edge), b = corridor.outline().get((edge + 1) % corridor.outline().size());
            float opening = 0;
            for (int direction = 0; direction < 6; direction++) {
                if (reach[direction] <= 0) { continue; }
                float[] border = side(direction);
                if (Math.abs(a.x() * border[0] + a.y() * border[1] - border[2]) >= .02f
                      || Math.abs(b.x() * border[0] + b.y() * border[1] - border[2]) >= .02f) { continue; }
                var neighbour = scene.neighbor(tile, direction);
                var beyond = building.corridors(neighbour);
                Point next = centre(neighbour.coords());
                double x = (a.x() + b.x()) / 2 + origin.x() - next.x() + border[0] * .02;
                double y = (a.y() + b.y()) / 2 + origin.y() - next.y() + border[1] * .02;
                for (Corridor other : beyond) {
                    if (area(other.outline().stream().map(p -> new float[] { p.x(), p.y() }).toList()).contains(x, y)) {
                        opening = Math.max(opening, Math.min(reach[direction], other.top() + (neighbour.elevation() - tile.elevation()) * LEVEL));
                    }
                }
            }
            for (Bulk bulk : building.bulks) {
                for (int side = 0; side < bulk.outline().size(); side++) {
                    float[] p = bulk.outline().get(side), q = bulk.outline().get((side + 1) % bulk.outline().size());
                    if (Line2D.ptSegDist(p[0], p[1], q[0], q[1], a.x() + origin.x(), a.y() + origin.y()) < .02
                          && Line2D.ptSegDist(p[0], p[1], q[0], q[1], b.x() + origin.x(), b.y() + origin.y()) < .02) {
                        opening = Math.max(opening, Math.min(corridor.top(), bulk.top() - tile.elevation() * LEVEL));
                    }
                }
            }
            result.add(opening);
        }
        return List.copyOf(result);
    }

    /** Recover the joined facade before detecting corners: a shared cut is not itself a structural turn. */
    private static Facade corridorCorners(BoardScene scene, BoardScene.Tile tile, Share share, Building building,
          float foot, RoofTier tier) {
        Point origin = centre(tile.coords());
        Corridor own = share.corridor();
        var reach = connections(scene, tile, building.asset, Math.max(1, tile.cover().height()), building.members);
        Area local = share.facade(), joined = new Area(local);
        Map<Coords, Area> owners = new LinkedHashMap<>(); owners.put(tile.coords(), local);
        Map<Area, Float> lowerRoofs = new LinkedHashMap<>();
        for (Bulk bulk : building.bulks) {
            float roof = bulk.top() - tile.elevation() * LEVEL;
            if (roof < own.top() - EPSILON) { lowerRoofs.put(area(bulk.outline()), roof); }
        }
        for (Corridor other : building.corridors(tile)) {
            if (other.top() < own.top() - EPSILON) { lowerRoofs.put(facadeArea(other, null, other.top(), origin), other.top()); }
        }
        for (int direction = 0; direction < 6; direction++) {
            if (reach[direction] <= 0) { continue; }
            var neighbour = scene.neighbor(tile, direction);
            float height = own.top() + (tile.elevation() - neighbour.elevation()) * LEVEL;
            for (Share beyond : building.shares(scene, neighbour)) {
                Corridor other = beyond.corridor();
                Point otherOrigin = centre(neighbour.coords());
                if (other.top() < height - EPSILON) {
                    lowerRoofs.put(facadeArea(other, null, other.top(), otherOrigin),
                          other.top() + (neighbour.elevation() - tile.elevation()) * LEVEL);
                    continue;
                }
                if (reach[direction] < own.top() - EPSILON) { continue; }
                Area surface = facadeArea(other, beyond.openings(), height, otherOrigin);
                joined.add(surface);
                owners.computeIfAbsent(neighbour.coords(), ignored -> new Area()).add(surface);
            }
        }
        var turns = turns(joined);
        List<Corner> result = new ArrayList<>();
        List<Chamfer> chamfers = new ArrayList<>();
        for (Turn turn : turns) {
            Point at = turn.at();
            Vector3 outward = new Vector3(turn.normal().x() + turn.side().x(), turn.normal().y() + turn.side().y(), 0).nor();
            Point normal = new Point(outward.x, outward.y);
            // Give a complete pillar to the facade just inside its corner. Exact shared cuts use board order,
            // rather than splitting the lens/body at a hex boundary or drawing two overlaid columns.
            boolean owner = tile.coords().equals(owner(owners, at, normal));
            // A convex upper corner beside an exterior-to-ground wall is external even when a lower wing
            // continues along that straight facade. Turns wholly over a lower roof remain white supports.
            boolean ground = exteriorNormal(building.outside, at) != null;
            boolean external = turn.convex() && ground;
            float bottom = ground ? 0 : Math.min(foot, own.top() - 3);
            // Step facades sit 1.1 units inside their share. Probe beyond that inset and its corner miter so the
            // foot lamp rests on the visible lower roof rather than disappearing into the storey beneath it.
            if (!ground) {
                for (var lower : lowerRoofs.entrySet()) {
                    if (lower.getKey().contains(at.x() + normal.x() * 3, at.y() + normal.y() * 3)) {
                        bottom = Math.max(bottom, lower.getValue());
                    }
                }
            }
            Point localAt = new Point(at.x() - origin.x(), at.y() - origin.y());
            Chamfer chamfer = null;
            if (turn.convex() && turn.cutback() >= 2 && building.bulks.stream().noneMatch(bulk -> bulk.near(at.x(), at.y(), 1))) {
                var world = new Chamfer(at, turn.normal(), turn.side(), turn.cutback(), 0, 0);
                Area wedge = world.removed(); wedge.intersect(joined);
                float firstBottom = ground ? 0 : bottom, sideBottom = firstBottom;
                for (var lower : lowerRoofs.entrySet()) {
                    if (lower.getKey().contains(world.a().x() + turn.normal().x() * 3, world.a().y() + turn.normal().y() * 3)) {
                        firstBottom = Math.max(firstBottom, lower.getValue());
                    }
                    if (lower.getKey().contains(world.b().x() + turn.side().x() * 3, world.b().y() + turn.side().y() * 3)) {
                        sideBottom = Math.max(sideBottom, lower.getValue());
                    }
                }
                Area part = new Area(local); part.intersect(wedge);
                if (!part.isEmpty()) {
                    chamfer = new Chamfer(localAt, turn.normal(), turn.side(), turn.cutback(), firstBottom, sideBottom);
                    chamfers.add(chamfer);
                }
            }
            if (owner) { result.add(new Corner(localAt, turn.normal(), turn.side(), bottom, external, false, chamfer)); }
        }
        for (Corner post : tier.posts().getOrDefault(tile.coords(), List.of())) {
            double x = post.at().x() + origin.x() - post.normal().x() * .1, y = post.at().y() + origin.y() - post.normal().y() * .1;
            if (local.intersects(x - .02, y - .02, .04, .04)) { result.add(post); }
        }
        return new Facade(List.copyOf(result), List.copyOf(chamfers));
    }

    /** A short, gentle return beside a substantial corner keeps its wall seam rather than a second crowded column. */
    private static boolean minorReturn(Turn turn, List<Turn> adjacent) {
        float limit = (float) Math.cos(Math.PI / 6);
        if (turn.convex() || turn.normal().x() * turn.side().x() + turn.normal().y() * turn.side().y() <= limit) { return false; }
        return adjacent.stream().anyMatch(other ->
              other.normal().x() * other.side().x() + other.normal().y() * other.side().y() <= limit
                    && Math.hypot(other.at().x() - turn.at().x(), other.at().y() - turn.at().y()) < 8);
    }

    /** The roof {@code level} model units above board zero, over every hex of the building that reaches it. */
    private static RoofTier roofTier(BoardScene scene, Building building, float level) {
        Map<Coords, Area> owners = new LinkedHashMap<>();
        for (Coords at : building.members) {
            var tile = scene.tile(at);
            for (Share share : building.shares(scene, tile)) {
                if (Math.abs(share.corridor().top() + tile.elevation() * LEVEL - level) >= EPSILON) { continue; }
                owners.computeIfAbsent(at, ignored -> new Area()).add(share.facade());
            }
        }
        var contours = boundaries(union(List.copyOf(owners.values())));
        return new RoofTier(terraces(contours, building.outside), flatPosts(contours, owners, building.outside));
    }

    /** The separate terraces of a roof's {@code contours}, the smallest first. */
    static List<Terrace> terraces(List<List<float[]>> contours, List<List<float[]>> outside) {
        List<Terrace> terraces = new ArrayList<>();
        for (var outline : contours) {
            double size = 0;
            float[] origin = outline.getFirst();
            for (int edge = 0; edge < outline.size(); edge++) {
                float[] a = outline.get(edge), b = outline.get((edge + 1) % outline.size());
                size += (double) (a[0] - origin[0]) * (b[1] - origin[1]) - (double) (b[0] - origin[0]) * (a[1] - origin[1]);
            }
            // Ignore holes; the smallest first prefers a separate island to an enclosing courtyard's outer contour.
            if (size > EPSILON) { terraces.add(new Terrace(area(outline), size, roofAxis(outline, outside))); }
        }
        terraces.sort(Comparator.comparingDouble(Terrace::size));
        return terraces;
    }

    /** Joined by halves: adding a thousand hexes one by one to a growing outline takes the square of their number. */
    private static Area union(List<Area> parts) {
        if (parts.size() <= 1) { return parts.isEmpty() ? new Area() : new Area(parts.getFirst()); }
        Area result = union(parts.subList(0, parts.size() / 2));
        result.add(union(parts.subList(parts.size() / 2, parts.size())));
        return result;
    }

    /** One panel grid per connected terrace, aligned to its longest exposed frontage rather than a hex cut. */
    private static Point roofAxis(List<float[]> terrace, List<List<float[]>> outside) {
        Point axis = new Point(1, 0);
        float longest = 0;
        boolean exposed = false;
        for (int edge = 0; edge < terrace.size(); edge++) {
            float[] a = terrace.get(edge), b = terrace.get((edge + 1) % terrace.size());
            float dx = b[0] - a[0], dy = b[1] - a[1], length = (float) Math.hypot(dx, dy);
            if (length < EPSILON) { continue; }
            Point exterior = exteriorNormal(outside, new Point((a[0] + b[0]) / 2, (a[1] + b[1]) / 2));
            boolean front = exterior != null && (exterior.x() * dy - exterior.y() * dx) / length >= .99f;
            if (exposed && !front || exposed == front && length <= longest + .02f) { continue; }
            float sign = dx < -EPSILON || Math.abs(dx) <= EPSILON && dy < 0 ? -1 : 1;
            axis = new Point(sign * dx / length, sign * dy / length);
            longest = length; exposed = front;
        }
        return axis;
    }

    /** Centre a white support on each long exterior section between corners or changes of roof height, on its owner. */
    private static Map<Coords, List<Corner>> flatPosts(List<List<float[]>> contours, Map<Coords, Area> owners,
          List<List<float[]>> outside) {
        Map<Coords, List<Corner>> result = new HashMap<>();
        for (var outline : contours) {
            for (int i = 0; i < outline.size(); i++) {
                float[] a = outline.get(i), b = outline.get((i + 1) % outline.size());
                float length = (float) Math.hypot(b[0] - a[0], b[1] - a[1]);
                if (length < 3 * LEVEL) { continue; }
                Point at = new Point((a[0] + b[0]) / 2, (a[1] + b[1]) / 2);
                Point normal = new Point((b[1] - a[1]) / length, (a[0] - b[0]) / length);
                Point exterior = exteriorNormal(outside, at);
                if (exterior == null || exterior.x() * normal.x() + exterior.y() * normal.y() < .99) { continue; }
                Coords owner = owner(owners, at, normal);
                if (owner == null) { continue; }
                Point origin = centre(owner);
                result.computeIfAbsent(owner, ignored -> new ArrayList<>()).add(new Corner(
                      new Point(at.x() - origin.x(), at.y() - origin.y()), normal, normal, 0, false, true, null));
            }
        }
        return result;
    }

    /** The hex whose share lies just inside a facade at {@code at}; the first in board order where shares meet. */
    private static Coords owner(Map<Coords, Area> owners, Point at, Point normal) {
        double x = at.x() - normal.x() * .1, y = at.y() - normal.y() * .1;
        return owners.entrySet().stream().filter(entry -> entry.getValue().intersects(x - .02, y - .02, .04, .04))
              .map(Map.Entry::getKey).min(Comparator.comparingInt(Coords::getX).thenComparingInt(Coords::getY)).orElse(null);
    }

    private static List<Turn> turns(Area footprint) {
        List<Turn> result = new ArrayList<>();
        for (List<float[]> outline : boundaries(footprint)) {
            List<Turn> boundary = new ArrayList<>();
            for (int i = 0; i < outline.size(); i++) {
                float[] previous = outline.get((i + outline.size() - 1) % outline.size()), at = outline.get(i);
                float[] next = outline.get((i + 1) % outline.size());
                Vector3 incoming = new Vector3(at[0] - previous[0], at[1] - previous[1], 0).nor();
                Vector3 outgoing = new Vector3(next[0] - at[0], next[1] - at[1], 0).nor();
                float turn = incoming.x * outgoing.y - incoming.y * outgoing.x;
                if (Math.abs(turn) < .01f) { continue; }
                float cutback = Math.min(MODULE_CHAMFER, .3f * Math.min(
                      (float) Math.hypot(at[0] - previous[0], at[1] - previous[1]),
                      (float) Math.hypot(next[0] - at[0], next[1] - at[1])));
                boundary.add(new Turn(new Point(at[0], at[1]), new Point(incoming.y, -incoming.x),
                      new Point(outgoing.y, -outgoing.x), turn > 0, cutback));
            }
            // Only adjoining turns can crowd a short return. Another wing across a narrow gap is unrelated.
            for (int i = 0; i < boundary.size(); i++) {
                Turn turn = boundary.get(i);
                if (!minorReturn(turn, List.of(boundary.get((i + boundary.size() - 1) % boundary.size()),
                      boundary.get((i + 1) % boundary.size())))) { result.add(turn); }
            }
        }
        return List.copyOf(result);
    }

    /** A height-step column faces the exterior wall below it, not sideways into the lower roof. */
    private static Point exteriorNormal(List<List<float[]>> boundaries, Point at) {
        Vector3 normal = new Vector3();
        for (var outline : boundaries) {
            for (int i = 0; i < outline.size(); i++) {
                float[] a = outline.get(i), b = outline.get((i + 1) % outline.size());
                if (Line2D.ptSegDist(a[0], a[1], b[0], b[1], at.x(), at.y()) >= 2.3) { continue; }
                normal.add(new Vector3(b[1] - a[1], a[0] - b[0], 0).nor());
            }
        }
        if (normal.len2() < EPSILON) { return null; }
        normal.nor();
        return new Point(normal.x, normal.y);
    }

    static List<List<float[]>> boundaries(Area footprint) {
        var result = outlines(footprint);
        for (var outline : result) {
            float[] a = outline.getFirst(), b = outline.get(1);
            float dx = b[0] - a[0], dy = b[1] - a[1], length = (float) Math.hypot(dx, dy);
            // Keep solid on the left, including courtyard holes whose winding is opposite to the outer outline.
            if (!footprint.contains((a[0] + b[0]) / 2 - dy / length * .02,
                  (a[1] + b[1]) / 2 + dx / length * .02)) { java.util.Collections.reverse(outline); }
        }
        return result;
    }

    private static Area facadeArea(Corridor corridor, List<Float> openings, float top, Point origin) {
        var walls = corridor.outline().stream().map(p -> new float[] { p.x(), p.y() }).toList();
        var facade = facadeBoundary(walls, openings, top).points();
        // The hex grid uses floats; weld the same world-space cut before Area union so a sub-texel rounding gap
        // cannot become a false, very thin courtyard with four extra corners.
        return area(facade.stream().map(p -> new float[] { Math.round((p[0] + origin.x()) * 100) / 100f,
              Math.round((p[1] + origin.y()) * 100) / 100f }).toList());
    }

    /** Connected triangles are solid junctions; unconnected bends and larger courtyards retain their open ground. */
    private static List<Span> spans(List<Link> links, List<Member> group, List<Bulk> bulks, Set<Coords> routed) {
        List<Span> result = new ArrayList<>();
        for (Link link : links) {
            float x = link.from().x(), y = link.from().y();
            float dx = link.to().x() - link.from().x(), dy = link.to().y() - link.from().y();
            float length = (float) Math.hypot(dx, dy);
            List<float[]> shape = new ArrayList<>();
            if (length < EPSILON) {
                // A hub tangent to the six corridor axes avoids tiny notches where an octagon met diagonal spans.
                Point anchor = centre(new Coords(0, 0));
                for (int corner = 0; corner < 6; corner++) {
                    Point a = centre(new Coords(0, 0).translated(corner)), b = centre(new Coords(0, 0).translated((corner + 1) % 6));
                    float[] p = meet(shifted(new float[] { 0, 0 }, new float[] { a.x() - anchor.x(), a.y() - anchor.y() }, MODULE_HALF),
                          shifted(new float[] { 0, 0 }, new float[] { b.x() - anchor.x(), b.y() - anchor.y() }, MODULE_HALF));
                    shape.add(new float[] { x + p[0], y + p[1] });
                }
            } else {
                float px = -dy / length * MODULE_HALF, py = dx / length * MODULE_HALF;
                shape.add(new float[] { x + px, y + py }); shape.add(new float[] { x - px, y - py });
                shape.add(new float[] { x + dx - px, y + dy - py }); shape.add(new float[] { x + dx + px, y + dy + py });
            }
            result.add(new Span(area(shape), link.top()));
        }
        Map<Coords, Member> members = new HashMap<>();
        for (Member member : group) { if (!member.ghost()) { members.put(member.coords(), member); } }
        Area taken = union(bulks.stream().map(bulk -> area(bulk.outline())).toList());
        for (Member a : members.values()) {
            // These two sectors visit every adjacent triangle once, from its westernmost/northernmost hex.
            for (int direction = 1; direction <= 2; direction++) {
                Member b = members.get(a.coords().translated(direction)), c = members.get(a.coords().translated(direction + 1));
                if (b == null || c == null || !joined(a, b) || !joined(a, c) || !joined(b, c)
                      || Math.min(a.top(), Math.min(b.top(), c.top())) <= Math.max(a.elevation(), Math.max(b.elevation(), c.elevation()))) { continue; }
                int top = 0;
                for (Member member : List.of(a, b, c)) {
                    if (routed.contains(member.coords())) { top = Math.max(top, member.top()); }
                }
                if (top == 0) { continue; }
                List<float[]> triangle = new ArrayList<>();
                for (Member member : List.of(a, b, c)) {
                    Point p = centre(member.coords()); triangle.add(new float[] { p.x(), p.y() });
                }
                Area junction = area(triangle);
                if (!junction.isEmpty()) { result.add(new Span(junction, top * LEVEL)); }
            }
        }
        // Fit every landing to the ring or its wing, including oblique links whose full-width end would cover the glass.
        for (Span span : result) { span.footprint().subtract(taken); }
        return result.stream().filter(span -> !span.footprint().isEmpty()).toList();
    }

    private static List<float[]> podiumOutline(Fit fit) {
        return podiumOutline(fit.x(), fit.y(), fit.podium());
    }

    private static List<float[]> podiumOutline(float x, float y, float radius) {
        List<float[]> result = new ArrayList<>(12);
        for (int corner = 0; corner < 12; corner++) {
            double angle = BAY * (corner + .5);
            result.add(new float[] { x + radius * (float) Math.cos(angle), y + radius * (float) Math.sin(angle) });
        }
        return result;
    }

    /** Union spans before cutting shares. Each separate docking roof meets its tallest incoming corridor. */
    private static List<Corridor> corridors(BoardScene.Tile tile, List<Span> footprints, boolean docking) {
        Point origin = centre(tile.coords());
        Area area = new Area();
        Map<Area, Float> spans = new LinkedHashMap<>();
        for (Span footprint : footprints) {
            if (!footprint.footprint().intersects(origin.x() - WIDTH / 2 - 1, origin.y() - HEIGHT / 2 - 1, WIDTH + 2, HEIGHT + 2)) { continue; }
            Area span = footprint.footprint().createTransformedArea(AffineTransform.getTranslateInstance(-origin.x(), -origin.y()));
            span.intersect(area(hex()));
            if (span.isEmpty()) { continue; }
            spans.put(span, footprint.top() - tile.elevation() * LEVEL);
            area.add(span);
        }
        List<Corridor> result = new ArrayList<>();
        for (List<float[]> points : outlines(area)) {
            List<float[]> polygon = counterClockwise(points);
            float top = Math.max(1, tile.cover().height()) * LEVEL;
            if (docking) {
                float incoming = 0;
                Area footprint = area(polygon);
                for (var span : spans.entrySet()) {
                    Area part = new Area(span.getKey()); part.intersect(footprint);
                    if (!part.isEmpty()) { incoming = Math.max(incoming, span.getValue()); }
                }
                top = Math.min(top, incoming);
            }
            result.add(new Corridor(polygon.stream().map(p -> new Point(p[0], p[1])).toList(), top));
        }
        return List.copyOf(result);
    }

    /** Polygon loops without union-produced collinear vertices; retain winding so holes can be distinguished. */
    private static List<List<float[]>> outlines(Area area) {
        List<List<float[]>> result = new ArrayList<>();
        List<float[]> polygon = new ArrayList<>();
        float[] point = new float[6];
        for (PathIterator path = area.getPathIterator(null); !path.isDone(); path.next()) {
            int segment = path.currentSegment(point);
            if (segment == PathIterator.SEG_MOVETO) { polygon = new ArrayList<>(); }
            if (segment == PathIterator.SEG_MOVETO || segment == PathIterator.SEG_LINETO) {
                polygon.add(new float[] { point[0], point[1] });
            } else if (segment == PathIterator.SEG_CLOSE) {
                // Area can leave collinear vertices or sub-pixel edges at shared cuts. They must not become
                // separate opening tags, offset steps or pairs of corner columns.
                for (int i = polygon.size() - 1; i >= 0 && polygon.size() > 2; i--) {
                    float[] a = polygon.get((i + polygon.size() - 1) % polygon.size()), b = polygon.get(i), c = polygon.get((i + 1) % polygon.size());
                    if (Math.hypot(b[0] - a[0], b[1] - a[1]) < .02
                          || Math.abs((b[0] - a[0]) * (c[1] - b[1]) - (b[1] - a[1]) * (c[0] - b[0]))
                                < Math.max(.002, .005 * Math.hypot(c[0] - a[0], c[1] - a[1]))) { polygon.remove(i); }
                }
                if (polygon.size() < 3) { continue; }
                result.add(polygon);
            }
        }
        return result;
    }

    private static Area area(List<float[]> polygon) {
        Path2D.Float path = new Path2D.Float();
        path.moveTo(polygon.getFirst()[0], polygon.getFirst()[1]);
        for (int index = 1; index < polygon.size(); index++) { path.lineTo(polygon.get(index)[0], polygon.get(index)[1]); }
        path.closePath(); return new Area(path);
    }

    /** A convex, counter-clockwise outline moved in by {@code by} on every edge (out where negative). */
    private static List<float[]> parapets(List<float[]> outline, float by) {
        int count = outline.size();
        List<float[]> result = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            float[] before = outline.get((i + count - 1) % count), at = outline.get(i), after = outline.get((i + 1) % count);
            result.add(offsetMeet(shifted(before, at, by), shifted(at, after, by), at));
        }
        return result;
    }

    /** The line through a to b moved left by {@code by}: a point on it and its direction. */
    private static float[] shifted(float[] a, float[] b, float by) {
        float dx = b[0] - a[0], dy = b[1] - a[1], length = (float) Math.hypot(dx, dy);
        return new float[] { a[0] - dy / length * by, a[1] + dx / length * by, dx, dy };
    }

    /** Where two lines (#shifted) meet. */
    private static float[] meet(float[] first, float[] second) {
        float cross = first[2] * second[3] - first[3] * second[2];
        float t = ((second[0] - first[0]) * second[3] - (second[1] - first[1]) * second[2]) / cross;
        return new float[] { first[0] + first[2] * t, first[1] + first[3] * t };
    }

    /** A tagged straight-wall vertex has parallel neighbours; retain its position on the inner offset line. */
    private static float[] offsetMeet(float[] first, float[] second, float[] at) {
        float length = (float) Math.hypot(first[2], first[3]);
        if (Math.abs(first[2] * second[3] - first[3] * second[2])
              > EPSILON * length * Math.hypot(second[2], second[3])) { return meet(first, second); }
        float nx = -first[3] / length, ny = first[2] / length;
        float inset = Math.max((first[0] - at[0]) * nx + (first[1] - at[1]) * ny,
              (second[0] - at[0]) * nx + (second[1] - at[1]) * ny);
        return new float[] { at[0] + nx * inset, at[1] + ny * inset };
    }

    /**
     * The entrances of a domed building as {@link Dome#entrances} gives them, in a stable order: the vehicle gates where
     * roads arrive ({@link #gates}) and the airlocks the hexes under its domes place ({@link #airlocks}), by the
     * nearest dome.
     */
    private static List<List<Float>> entrances(BoardScene scene, List<Member> group, List<Fit> fits,
          String asset, Set<Coords> routed, Set<Coords> winged) {
        var kit = equipment();
        List<List<Float>> result = new ArrayList<>();
        fits.forEach(fit -> result.add(new ArrayList<>()));
        if (fits.isEmpty()) { return result; }
        var none = java.util.Collections.nCopies(fits.size(), List.<Float>of());
        var bare = java.util.Collections.nCopies(fits.size(), List.<Wing>of());
        List<float[]> points = new ArrayList<>();
        for (Member member : group) {
            if (member.ghost()) { continue; }
            var tile = scene.tile(member.coords());
            float shift = Math.max(0, fits.get(nearest(fits, member.coords())).base() - tile.elevation()) * LEVEL;
            float cx = HexTile.centerX(member.coords(), WIDTH), cy = HexTile.centerY(member.coords(), HEIGHT);
            boolean annex = annex(fits, member.coords());
            var connected = connections(scene, tile, asset, Math.max(1, tile.cover().height()));
            // Its vehicle gates, in to the podium, or on an annex to its wing (an annex standing as a block keeps
            // airlocks at its facade, #airlocks).
            if (!annex || winged.contains(member.coords())) {
                for (Gate gate : gates(scene, tile, connected)) {
                    float x = cx + gate.x(), y = cy + gate.y(), back = GATE_DEPTH - 2;
                    // Out along its road to where it stands clear of the podium.
                    for (Fit fit : annex ? List.<Fit>of() : fits) {
                        while (podium(x - gate.ux() * back - fit.x(), y - gate.uy() * back - fit.y()) < fit.podium()) { x += gate.ux(); y += gate.uy(); }
                    }
                    points.add(new float[] { x, y, gate.ux(), gate.uy(), gate.floor() + tile.elevation() * LEVEL, 1,
                          annex ? (float) Math.hypot(gate.x(), gate.y()) : 0 });
                }
            }
            if (annex) { continue; }
            plinth(connected, PLINTH + shift);
            for (Gear airlock : airlocks(kit, scene, tile, PLINTH + shift, connected,
                  domes(fits, member.coords(), tile.elevation(), none, bare,
                        pierFeet(fits, tile.elevation(), List.of(), List.of())), false, false)) {
                // Turned clockwise from +y (#frame).
                double facing = Math.toRadians(airlock.angle());
                points.add(new float[] { cx + airlock.x(), cy + airlock.y(), (float) Math.sin(facing),
                      (float) Math.cos(facing), airlock.z() + tile.elevation() * LEVEL, 0, 0 });
            }
        }
        points.sort(Comparator.<float[]>comparingDouble(point -> point[0]).thenComparingDouble(point -> point[1]));
        for (float[] point : points) {
            int nearest = 0;
            for (int index = 1; index < fits.size(); index++) {
                if (Math.hypot(point[0] - fits.get(index).x(), point[1] - fits.get(index).y())
                      < Math.hypot(point[0] - fits.get(nearest).x(), point[1] - fits.get(nearest).y())) { nearest = index; }
            }
            result.get(nearest).addAll(List.of(point[0] - fits.get(nearest).x(), point[1] - fits.get(nearest).y(), point[2],
                  point[3], point[4] - fits.get(nearest).base() * LEVEL - PLINTH, point[5], point[6]));
        }
        return result;
    }

    // ---- Support pieces ------------------------------------------------------------------------------------------------

    private static final String EQUIPMENT = "buildings/multihex/lunar-equipment.glb";
    private static volatile BoardKit<Equipment> equipment = new BoardKit<>(BoardMultiHexBuilding::loadEquipment);

    /** A reload publishes the kit afresh; in-flight terrain workers keep the copy they hold. */
    static void reload() {
        equipment = new BoardKit<>(BoardMultiHexBuilding::loadEquipment);
        GeneratedMesh.reload();
    }

    static Equipment equipment() { return equipment.get(); }

    private static Equipment loadEquipment() {
        File models = new File(Configuration.dataDir(), "models");
        List<RigidGlb.Data> lods;
        try {
            lods = GpuBuilding.lods(RigidGlb.loadLods(new File(models, EQUIPMENT), models.toPath()))
                  .stream().map(RigidGlb.Data.class::cast).toList();
        } catch (RuntimeException failure) {
            // An interrupted read (a board closed meanwhile) is not kept: the next board reads the kit afresh.
            if (Thread.currentThread().isInterrupted()) { throw failure; }
            LOGGER.warn("Multi-hex buildings draw without their support pieces: cannot read {}: {}", EQUIPMENT,
                  failure.getMessage());
            return new Equipment(List.of(), Map.of());
        }
        Map<String, BoundingBox> bounds = new HashMap<>();
        var near = lods.getFirst();
        for (int index = 0; index < near.nodes.size(); index++) {
            var node = near.nodes.get(index);
            var box = new BoundingBox().inf();
            ConnectedKit.triangles(near, node, new Matrix4()).forEach(box::ext);
            bounds.put(node.id.replaceFirst("-lod0$", ""), box);
        }
        return new Equipment(lods, Map.copyOf(bounds));
    }

    /** What stands on a dome's rim (nothing with a {@code clean} roof) and on its floor, about its centre and foot. */
    private static List<Gear> fittings(Design design, Dome placed, boolean clean) {
        var kit = equipment();
        List<Gear> result = new ArrayList<>();
        if (kit.lods().isEmpty()) { return result; }
        var dome = placed.centred();
        if (!clean) {
            rimFittings(result, dome);
            wingFittings(result, kit, dome);
        }
        for (Plot plot : plots(design, dome)) {
            plotFittings(result, kit, dome, plot);
            // Lamps in the street beside it.
            for (float from = plot.inner() + 7; hub(dome) > 0 && from < plot.outer(); from += 21) {
                stand(result, "lamp", dome, from, plot.from() + Math.asin((plot.verge() - .7) / from), floor(dome), 1);
            }
        }
        float hub = hub(dome);
        if (hub > 0) { stand(result, "basin", dome, 0, 0, floor(dome), hub / 13); }
        return result;
    }

    /** What stands on this hex: its shares of the domes' fittings and what its corridors' roofs hold. */
    private static List<Gear> fittings(Building building, Design design, BoardScene.Tile tile, List<Dome> domes, List<Tunnel> tunnels) {
        List<Gear> result = new ArrayList<>();
        for (int dome = 0; dome < domes.size(); dome++) {
            result.addAll(share(domes.get(dome), building.fittings(design, dome, domes.get(dome)), building.ground(tile)));
        }
        if (!building.clean) { result.addAll(roofFittings(tile.coords(), domes, tunnels)); }
        return result;
    }

    /** Whether what stands at a point is this hex's: a point on a hexside is one hex's alone, a hair to its south-west. */
    private static boolean owns(List<float[]> ground, float x, float y) { return inside(ground, x + .013f, y + .007f); }

    /** Those of a dome's fittings whose middles lie over a hex's ground. */
    private static List<Gear> share(Dome dome, List<Gear> fittings, List<float[]> ground) {
        List<Gear> result = new ArrayList<>();
        for (Gear gear : fittings) {
            float x = dome.x() + gear.x(), y = dome.y() + gear.y();
            if (owns(ground, x, y)) { result.add(new Gear(gear.piece(), x, y, dome.foot() + gear.z(), gear.angle(), gear.scale())); }
        }
        return result;
    }

    /** The fittings that leave room for the objects placed by hand on {@code tile}: those stand instead. */
    private static List<Gear> clearOfObjects(BoardScene.Tile tile, List<Gear> fittings) {
        return fittings.stream().filter(gear -> tile.features().stream().noneMatch(feature -> feature.decoration() != null
              && Math.hypot(feature.x() - gear.x(), feature.y() - gear.y()) < 12)).toList();
    }

    /** Adds {@code piece} at a distance and an angle (radians from +x) from the dome's centre, facing outward. */
    private static void stand(List<Gear> result, String piece, Dome dome, float from, double angle, float z, float scale) {
        float x = dome.x() + from * (float) Math.cos(angle), y = dome.y() + from * (float) Math.sin(angle);
        result.add(new Gear(piece, x, y, z, 90 - (float) Math.toDegrees(angle), scale));
    }

    /**
     * The rim's fittings, as on the printed lunar map: a gatehouse over each entrance, a docking clamp on every other
     * side, on those between three armor blocks or, round a small dome, a cooling unit, and vents, hatches, equipment and service lines along the bays between, clear of the wings and corridors
     * that join the ring.
     */
    private static void rimFittings(List<Gear> result, Dome dome) {
        var random = new SplittableRandom(dome.seed());
        float flat = dome.podium() * CORNER, top = dome.ring();
        // Between the ring beam and the coping.
        float inner = dome.radius() + 1.7f, outer = flat - RIM - .3f, scale = Math.clamp((outer - inner) / 6.4f, .5f, 1);
        List<double[]> taken = new ArrayList<>();
        for (int corner = 0; corner < 12; corner++) {
            // A corridor's roof reaches the rim here.
            if (dome.pierFeet().get(corner) > top - 15 * scale) { taken.add(new double[] { BAY * (corner + .5), dome.podium() * .2 }); }
        }
        var entrances = dome.entrances();
        float house = Math.min(1, (flat - dome.radius() - 1.4f) / 13);
        for (int at = 0; at < entrances.size(); at += 7) {
            if (entrances.get(at + 6) > 0) { continue; }
            float back = entrances.get(at + 5) > 0 ? GATE_DEPTH : 0;
            double angle = Math.atan2(entrances.get(at + 1) - back * entrances.get(at + 3),
                  entrances.get(at) - back * entrances.get(at + 2));
            if (!clear(taken, angle, 10 * house, flat) || dome.height() < 20) { continue; }
            stand(result, "gatehouse", dome, flat, angle, top, house);
            taken.add(new double[] { angle, 12.5 * house });
        }
        float half = flat * (float) Math.tan(BAY / 2) - 5.5f * scale;
        for (int bay = 0; bay < 12; bay++) {
            double angle = BAY * bay;
            float ux = (float) Math.cos(angle), uy = (float) Math.sin(angle), x = ux * (flat + 2), y = uy * (flat + 2);
            if (dome.height() <= 12 || dome.wings().stream().anyMatch(wing -> area(wing.about(0, 0)).contains(x, y))) { continue; }
            if (bay % 2 == 0) {
                if (!clear(taken, angle, 4 * scale, flat)) { continue; }
                stand(result, "clamp", dome, flat - 1, angle, top, scale);
                taken.add(new double[] { angle, 5 * scale });
            } else if (half > 30) {
                for (int block = -1; block <= 1; block++) {
                    float along = block * 11.5f;
                    if (!clear(taken, angle + Math.atan(along / flat), 4.2f, flat)) { continue; }
                    result.add(new Gear("block", dome.x() + ux * flat - uy * along, dome.y() + uy * flat + ux * along, top,
                          90 - (float) Math.toDegrees(angle), 1));
                }
                taken.add(new double[] { angle, 16 });
            } else if (clear(taken, angle, 11.5f * scale, flat)) {
                float middle = (inner + outer) / 2;
                result.add(new Gear("louvre", dome.x() + ux * middle, dome.y() + uy * middle, top + PLATE_RISE,
                      -(float) Math.toDegrees(angle), scale));
                taken.add(new double[] { angle, 11.5 * scale });
            }
        }
        int slots = (int) (2 * half / (15 * scale));
        for (int bay = 0; bay < 12; bay++) {
            double middle = BAY * bay;
            for (int slot = 0; slot < slots; slot++) {
                float along = (slot + .5f) * 2 * half / slots - half;
                String piece = RIM_GEAR.get(random.nextInt(RIM_GEAR.size()));
                boolean edge = piece.equals("pipes");
                float out = edge ? flat : (inner + outer) / 2;
                if (piece.isEmpty() || !clear(taken, middle + Math.atan(along / out), 7 * scale, flat)) { continue; }
                // Square to the bay's straight edge, not to the centre.
                float ux = (float) Math.cos(middle), uy = (float) Math.sin(middle);
                float x = dome.x() + ux * out - uy * along, y = dome.y() + uy * out + ux * along;
                result.add(new Gear(piece, x, y, top + PLATE_RISE, 90 - (float) Math.toDegrees(middle), scale));
            }
        }
    }

    /** The pieces a unit can stand on, as on the painted numbers, a hand high at most. */
    private static final Set<String> FLUSH = Set.of("louvre", "skylights");
    /** Where a unit stands on a roof, round its hex's middle. */
    private static final float STAND = 14;

    /**
     * What stands on a dome's wings, as on the printed lunar map: on a tower its number between a loading bay and skylights,
     * or on a broad one a turret away from the run; on a deck, between two rails each, a pair of flush cooling grilles, then
     * a turret or a machinery well, brackets against the towers and a docking clamp on its outer wall.
     */
    private static void wingFittings(List<Gear> result, Equipment kit, Dome dome) {
        int towers = 0, decks = 0;
        for (Wing wing : dome.wings()) {
            var outline = wing.about(0, 0);
            float z = wing.top() + PLATE_RISE;
            var roof = offset(wing, outline, (wing.facing() == null ? DECK_ARMOR : TOWER_ARMOR)[TOWER_ARMOR.length - 1][0]);
            var placed = new ArrayList<Area>();
            if (wing.facing() != null) {
                Point at = wing.middles().getFirst(), way = wing.facing();
                // The side away from the run, where a broad tower's roof has room for a turret.
                float side = way.x() * at.y() - way.y() * at.x() > 0 ? 1 : -1;
                if (place(result, kit, dome, wing, roof, placed, "turret", at, way, -1, 24 * side, 0, z)) {
                    place(result, kit, dome, wing, roof, placed, "hatch", at, way, 2, -19.5f * side, 0, z);
                    continue;
                }
                // Read from the south, whichever way the tower faces.
                place(result, kit, dome, wing, roof, placed, "mark" + (towers++ % 6 + 1), at, way, 0, 0, way.y() < -.1f ? 180 : 0, z);
                boolean front = place(result, kit, dome, wing, roof, placed, "bay", at, way, 25.2f, 0, 0, z)
                      || place(result, kit, dome, wing, roof, placed, "skylights", at, way, 19.3f, 0, 0, z);
                if (!front || !place(result, kit, dome, wing, roof, placed, "skylights", at, way, -20, 0, 180, z)) {
                    place(result, kit, dome, wing, roof, placed, "vents", at, way, -18, 0, 0, z);
                }
                place(result, kit, dome, wing, roof, placed, "skylights", at, way, -33, 0, 180, z);
                continue;
            }
            float runX = 0, runY = 0;
            for (Point middle : wing.middles()) { runX += middle.x(); runY += middle.y(); }
            for (int edge = 0; edge < outline.size(); edge++) {
                float[] a = outline.get(edge), b = outline.get((edge + 1) % outline.size());
                float length = (float) Math.hypot(b[0] - a[0], b[1] - a[1]), nx = (b[1] - a[1]) / length, ny = (a[0] - b[0]) / length;
                if (!wing.wall(edge)) {
                    float x = (a[0] + b[0]) / 2, y = (a[1] + b[1]) / 2;
                    if (length < 24 || Math.hypot(x, y) < dome.podium() + 1) { continue; }
                    place(result, kit, dome, wing, roof, placed, "bracket", new Point(x, y), new Point(-nx, -ny), .3f, 0, 0, z);
                } else if (length > 60) {
                    // Towards the end of the outer wall farther along the run.
                    float from = (a[0] * runX + a[1] * runY) / (float) Math.hypot(a[0], a[1]) < (b[0] * runX + b[1] * runY) / (float) Math.hypot(b[0], b[1])
                          ? 28 : length - 28;
                    float x = a[0] - ny * from, y = a[1] + nx * from;
                    var entrances = dome.entrances();
                    boolean free = true;
                    for (int at = 0; at < entrances.size(); at += 7) { free &= Math.hypot(entrances.get(at) - x, entrances.get(at + 1) - y) > 26; }
                    if (free) { result.add(new Gear("clamp", x - nx * 6, y - ny * 6, wing.top(), 90 - (float) Math.toDegrees(Math.atan2(ny, nx)), 1.2f)); }
                }
            }
            // In the middle between each two rails (#deckRoof) or as near to it as they fit, the grilles beside the inmost tower.
            var sectors = new ArrayList<float[]>();
            for (double angle = SECTOR; angle < 2 * Math.PI; angle += 2 * SECTOR) {
                float ux = (float) Math.cos(angle), uy = (float) Math.sin(angle);
                var across = crossings(roof, 0, 0, ux, uy);
                if (across.size() > 1) { sectors.add(new float[] { ux, uy, across.getFirst()[0], across.getLast()[0] }); }
            }
            sectors.sort(Comparator.comparingDouble(sector -> -Math.abs(sector[1])));
            boolean grilles = false;
            for (float[] sector : sectors) {
                var way = new Point(sector[0], sector[1]);
                float middle = (sector[2] + sector[3]) / 2, half = (float) (sector[2] * Math.sin(SECTOR)) - 1;
                var at = new Point(way.x() * middle, way.y() * middle);
                if (!grilles) {
                    for (float across = 5 - half; across + 15.2f <= half && !grilles; across++) {
                        if (!place(result, kit, dome, wing, roof, placed, "louvre", at, way, 0, across, 0, z)) { continue; }
                        grilles = place(result, kit, dome, wing, roof, placed, "louvre", at, way, 0, across + 10.2f, 0, z);
                        if (!grilles) { result.removeLast(); placed.removeLast(); }
                    }
                    if (grilles) { continue; }
                }
                boolean done = false;
                for (String piece : decks++ % 2 == 0 ? List.of("turret", "pit", "unit") : List.of("pit", "unit", "hatch")) {
                    float wide = kit.bounds().get(piece).getWidth() / 2;
                    for (float off = 0; off + wide <= half && !done; off += 2) {
                        done = place(result, kit, dome, wing, roof, placed, piece, at, way, -2, off, 0, z)
                              || place(result, kit, dome, wing, roof, placed, piece, at, way, -2, -off, 0, z);
                    }
                }
            }
        }
    }

    /**
     * Adds {@code piece} on a wing's roof where it fits: {@code along} and to the left ({@code across}) of a point facing
     * {@code way}, turned by {@code turn} degrees; only a {@link #FLUSH} one lies where a unit stands. Whether it did.
     */
    private static boolean place(List<Gear> result, Equipment kit, Dome dome, Wing wing, List<float[]> roof, List<Area> placed, String piece,
          Point at, Point way, float along, float across, float turn, float z) {
        float x = at.x() + way.x() * along - way.y() * across, y = at.y() + way.y() * along + way.x() * across;
        var gear = new Gear(piece, x, y, z, 90 - (float) Math.toDegrees(Math.atan2(way.y(), way.x())) + turn);
        var footprint = footprint(kit, gear);
        if (footprint.isEmpty()) { return false; }
        Area ground = area(footprint), out = new Area(ground);
        out.subtract(area(roof));
        if (!out.isEmpty() && !piece.equals("bracket")) { return false; }
        if (!piece.startsWith("mark") && !FLUSH.contains(piece) && wing.middles().stream().anyMatch(middle -> near(footprint, middle))) { return false; }
        for (Area other : placed) {
            Area shared = new Area(other); shared.intersect(ground);
            if (!shared.isEmpty()) { return false; }
        }
        placed.add(ground);
        return result.add(gear);
    }

    private static boolean near(List<float[]> footprint, Point middle) {
        for (int edge = 0; edge < 4; edge++) {
            float[] a = footprint.get(edge), b = footprint.get((edge + 1) % 4);
            if (Line2D.ptSegDist(a[0], a[1], b[0], b[1], middle.x(), middle.y()) < STAND) { return true; }
        }
        return inside(footprint, middle.x(), middle.y());
    }

    /** What a rim's bays hold, by chance; an empty name leaves the armor bare. */
    private static final List<String> RIM_GEAR = List.of("vents", "vents", "vents", "hatch", "hatch", "unit", "pipes", "", "");
    /** What an annex's roof holds, by chance. */
    private static final List<String> ROOF_GEAR = List.of("vents", "vents", "hatch", "unit", "plant", "hatch", "", "");

    private static boolean clear(List<double[]> taken, double angle, float half, float radius) {
        return taken.stream().allMatch(other -> Math.abs(Math.IEEEremainder(angle - other[0], 2 * Math.PI)) * radius >= half + other[1]);
    }

    /** Fittings on the corridors' roofs, in the middle of the roof panels they fit, clear of where a unit stands. */
    private static List<Gear> roofFittings(Coords at, List<Dome> domes, List<Tunnel> tunnels) {
        var kit = equipment();
        List<Gear> result = new ArrayList<>();
        if (kit.lods().isEmpty()) { return result; }
        for (Tunnel tunnel : tunnels) {
            var outline = tunnel.outline().stream().map(point -> new float[] { point.x(), point.y() }).toList();
            Area roof = area(outline);
            for (Chamfer chamfer : tunnel.chamfers()) { roof.subtract(chamfer.removed()); }
            var axis = tunnel.roofAxis();
            for (int[] cell : cells(outline, tunnel.origin(), axis, PANEL)) {
                var random = cellRandom(cell);
                String piece = ROOF_GEAR.get(random.nextInt(ROOF_GEAR.size()));
                float along = (cell[0] + .5f) * PANEL, across = (cell[1] + .5f) * PANEL;
                float x = along * axis.x() + across * axis.y() - tunnel.origin().x();
                float y = along * axis.y() - across * axis.x() - tunnel.origin().y();
                if (piece.isEmpty() || !owns(hex(), x, y) || Math.hypot(x, y) < 14) { continue; }
                var gear = new Gear(piece, x, y, tunnel.top() + PLATE_RISE,
                      90 - (float) Math.toDegrees(Math.atan2(axis.y(), axis.x())) + 90 * random.nextInt(4));
                boolean fits = footprint(kit, gear).stream().allMatch(corner -> roof.contains(corner[0], corner[1])
                      && clearOfWalls(tunnel, corner)
                      && domes.stream().allMatch(dome -> Math.hypot(corner[0] - dome.x(), corner[1] - dome.y()) > dome.podium() + 3));
                if (fits) { result.add(gear); }
            }
        }
        return result;
    }

    /** Whether a point on a corridor's roof keeps off its coping, which an edge open to a neighbour's roof has none of. */
    private static boolean clearOfWalls(Tunnel tunnel, float[] point) {
        for (int edge = 0; edge < tunnel.outline().size(); edge++) {
            Point a = tunnel.outline().get(edge), b = tunnel.outline().get((edge + 1) % tunnel.outline().size());
            if (tunnel.openings().get(edge) < tunnel.top() - EPSILON
                  && Line2D.ptSegDist(a.x(), a.y(), b.x(), b.y(), point[0], point[1]) < BEVEL + .5f) { return false; }
        }
        return tunnel.chamfers().stream().allMatch(cut -> Line2D.ptSegDist(cut.a().x(), cut.a().y(), cut.b().x(), cut.b().y(),
              point[0], point[1]) >= BEVEL + .5f);
    }

    /** Square cells of side {@code size} on the board, along {@code axis}, that touch {@code outline}'s bounds. */
    private static List<int[]> cells(List<float[]> outline, Point origin, Point axis, float size) {
        float[] low = { Float.MAX_VALUE, Float.MAX_VALUE }, high = { -Float.MAX_VALUE, -Float.MAX_VALUE };
        for (float[] point : outline) {
            float x = point[0] + origin.x(), y = point[1] + origin.y();
            float[] at = { x * axis.x() + y * axis.y(), x * axis.y() - y * axis.x() };
            for (int k = 0; k < 2; k++) { low[k] = Math.min(low[k], at[k]); high[k] = Math.max(high[k], at[k]); }
        }
        List<int[]> result = new ArrayList<>();
        for (int i = (int) Math.floor(low[0] / size); i * size < high[0]; i++) {
            for (int j = (int) Math.floor(low[1] / size); j * size < high[1]; j++) { result.add(new int[] { i, j }); }
        }
        return result;
    }

    private static SplittableRandom cellRandom(int[] cell) {
        return new SplittableRandom(cell[0] * 73_856_093L ^ cell[1] * 19_349_663L);
    }

    // ---- Under the glass -----------------------------------------------------------------------------------------------

    /** What a plot of a dome's floor holds. */
    private enum Use { LAWN, WATER, FARM, HOMES, WORKS }

    /**
     * A plot of a dome's floor: its distances from the centre and the angles of the streets' middles either side of it
     * (radians), half a street ({@code verge}) from each.
     */
    private record Plot(Use use, float inner, float outer, double from, double to, float verge, long seed) {
        /** Whether a point, relative to the dome's centre, lies on it, {@code margin} in from its edges. */
        boolean holds(float x, float y, float margin) {
            double distance = Math.hypot(x, y), angle = Math.atan2(y, x) - from;
            angle -= Math.floor(angle / (2 * Math.PI)) * 2 * Math.PI;
            return distance >= inner + margin && distance <= outer - margin && angle < to - from
                  && distance * Math.sin(Math.min(angle, Math.PI / 2)) >= verge + margin
                  && distance * Math.sin(Math.min(to - from - angle, Math.PI / 2)) >= verge + margin;
        }

        /** Its pond's middle, and its shore's distance from there at each angle: an uneven round. */
        float pondX() { return (inner + outer) / 2 * (float) Math.cos((from + to) / 2); }

        float pondY() { return (inner + outer) / 2 * (float) Math.sin((from + to) / 2); }

        float pond(double turn) {
            double room = Math.min(Math.min((outer - inner) / 2, 26), (inner + outer) / 2 * Math.sin(Math.min(Math.PI, to - from) / 2) - verge);
            double phase = (seed & 1023) * Math.PI / 512;
            return (float) (room * (.68 + .12 * Math.sin(2 * turn + phase) + .06 * Math.sin(3 * turn - 2 * phase)));
        }

        /** Whether a tree may root here: on a lawn, off its pond's shore. */
        boolean plants(float x, float y) {
            if (use != Use.LAWN && use != Use.WATER || !holds(x, y, 6)) { return false; }
            float dx = x - pondX(), dy = y - pondY();
            return use == Use.LAWN || Math.hypot(dx, dy) > 1.2f * pond(Math.atan2(dy, dx)) + 2;
        }
    }

    /** A colony's plots in their usual shares. */
    private static final List<Use> PLOTS = List.of(Use.HOMES, Use.HOMES, Use.HOMES, Use.FARM, Use.LAWN, Use.WORKS);

    /** The plaza in the middle of a dome's floor; a small dome has none. */
    private static float hub(Dome dome) { return dome.radius() < 40 ? 0 : 13; }

    /**
     * The plots of a dome's floor round its plaza, streets between them: one straight through from north to south, as
     * on the printed lunar map. A biodome is a park whose one other path forks off to a side, a field in the fork; a
     * glass dome houses a colony on rings of smaller plots.
     */
    private static List<Plot> plots(Design design, Dome dome) {
        List<Plot> result = new ArrayList<>();
        var random = new SplittableRandom(dome.seed() + 1);
        float hub = hub(dome), reach = dome.radius() - 1.4f, verge = hub > 0 ? 2.8f : 1.2f;
        if (design == Design.BIODOME) {
            verge = Math.clamp(dome.radius() * .045f, 1.2f, 5);
            double fork = Math.toRadians(42 + random.nextInt(12)), north = Math.PI / 2, south = -north;
            boolean east = random.nextInt(2) == 0;
            float inner = hub > 0 ? hub + verge : 0, outer = reach - 1;
            result.add(new Plot(Use.WATER, inner, outer, east ? north : south, east ? 3 * north : north, verge, random.nextLong()));
            result.add(new Plot(Use.FARM, inner, outer, east ? south : -north - fork, east ? south + fork : south, verge, random.nextLong()));
            result.add(new Plot(Use.LAWN, inner, outer, east ? south + fork : north, east ? north : 3 * north - fork, verge, random.nextLong()));
            return result;
        }
        int rings = Math.max(1, Math.round((reach - hub) / 48));
        for (int ring = 0; ring < rings; ring++) {
            float depth = (reach - hub) / rings, inner = hub + ring * depth, outer = inner + depth;
            int sectors = hub > 0 ? 6 * (ring + 1) : 3;
            List<Use> uses = new ArrayList<>();
            for (int sector = 0; sector < sectors; sector++) {
                if (uses.isEmpty()) { uses.addAll(PLOTS); }
                Use use = uses.remove(random.nextInt(uses.size()));
                double turn = 2 * Math.PI / sectors, from = Math.PI / 2 + sector * turn;
                result.add(new Plot(use, inner + (hub > 0 || ring > 0 ? verge : 0), outer - (ring < rings - 1 ? verge : 1), from,
                      from + turn, verge, random.nextLong()));
            }
        }
        return result;
    }

    /** What a plot holds, the larger pieces first: each is set as often as its count, where it still fits. */
    private static final Map<Use, List<Map.Entry<String, Integer>>> FURNITURE = Map.of(
          Use.HOMES, List.of(Map.entry("tower", 1), Map.entry("pod", 4), Map.entry("array", 1), Map.entry("unit", 3), Map.entry("hatch", 2)),
          Use.FARM, List.of(Map.entry("array", 1), Map.entry("planter", 24), Map.entry("unit", 2)),
          Use.WORKS, List.of(Map.entry("tanks", 1), Map.entry("plant", 4), Map.entry("vents", 2), Map.entry("unit", 3)),
          Use.LAWN, List.of(), Use.WATER, List.of());

    /**
     * Furnishes a plot in tidy rows square to its middle line: each piece at the first spot, from the plaza out, that
     * keeps clear of the plot's edges, the pieces before it and the glass over it.
     */
    private static void plotFittings(List<Gear> result, Equipment kit, Dome dome, Plot plot) {
        var random = new SplittableRandom(plot.seed());
        double middle = (plot.from() + plot.to()) / 2, half = Math.min(1.2, (plot.to() - plot.from()) / 2);
        float ux = (float) Math.cos(middle), uy = (float) Math.sin(middle), floor = floor(dome);
        List<float[]> taken = new ArrayList<>();
        for (var entry : FURNITURE.get(plot.use())) {
            var box = kit.bounds().get(entry.getKey());
            for (int copy = 0; copy < entry.getValue(); copy++) {
                boolean turned = random.nextInt(3) == 0, upstairs = random.nextBoolean();
                // Half the room it takes along the rows and out from the plaza, with a lane round it.
                float wide = box.getWidth() / 2 + 1.4f, tall = box.getHeight() / 2 + 1.4f, top = floor + box.max.z + 1.5f;
                float[] spot = turned ? spot(dome, plot, half, tall, wide, top, taken) : spot(dome, plot, half, wide, tall, top, taken);
                if (spot == null) {
                    turned = !turned;
                    spot = turned ? spot(dome, plot, half, tall, wide, top, taken) : spot(dome, plot, half, wide, tall, top, taken);
                }
                if (spot == null) { break; }
                float along = spot[2], deep = spot[3];
                taken.add(spot);
                float x = dome.x() + ux * spot[1] - uy * spot[0], y = dome.y() + uy * spot[1] + ux * spot[0];
                float angle = 90 - (float) Math.toDegrees(middle) + (turned ? 90 : 0);
                result.add(new Gear(entry.getKey(), x, y, floor, angle));
                if (entry.getKey().equals("pod") && upstairs
                      && dome.glass((float) Math.hypot(Math.abs(spot[0]) + along, spot[1] + deep)) > floor + POD + box.max.z + 1.5f) {
                    result.add(new Gear("pod", x, y, floor + POD, angle));
                }
            }
        }
    }

    /** The first free spot on a plot for a piece of these half sizes and this top: across, out, and the half sizes; or null. */
    private static float[] spot(Dome dome, Plot plot, double half, float along, float deep, float top, List<float[]> taken) {
        for (float out = plot.inner() + deep; out <= plot.outer() - deep; out += 3) {
            float room = (float) ((out - deep) * Math.tan(half) - plot.verge() / Math.cos(half)) - along;
            for (int step = 0; step * 3 <= room; step++) {
                for (int side = -1; side <= 1; side += 2) {
                    float[] at = { step * 3 * side, out, along, deep };
                    float corner = (float) Math.hypot(Math.abs(at[0]) + along, out + deep);
                    if (corner < plot.outer() && dome.glass(corner) > top
                          && taken.stream().noneMatch(other -> Math.abs(other[0] - at[0]) < other[2] + at[2]
                                && Math.abs(other[1] - at[1]) < other[3] + at[3])) { return at; }
                }
            }
        }
        return null;
    }

    /** A pod's height to the roof another stands on. */
    private static final float POD = 8.75f;

    /**
     * An airlock at each closed hexside a road or a corridor (a ground rail) arrives at, facing it on its axis (a road
     * meets a closed hexside square at its middle, BoardRoad#layout), on the plinth at {@code top} (a colony slab
     * road's deck where one arrives, GpuRoads#SLAB_RISE): an annex's
     * ({@code blocks}) always, its module keeping clear of it (#annexModule) or in front of the {@code block} it stands
     * as, else where it fits clear of the podiums.
     */
    private static List<Gear> airlocks(Equipment kit, BoardScene scene, BoardScene.Tile tile, float top, Float[] reach,
          List<Dome> domes, boolean blocks, boolean block) {
        var bounds = kit.bounds().get("airlock");
        if (bounds == null) { return new ArrayList<>(); }
        float[] heights = new float[6];
        for (int direction = 0; direction < 6; direction++) { heights[direction] = reach[direction]; }
        List<float[]> base = outline(closed(heights, 0), SETBACK - .01f);
        List<Gear> result = new ArrayList<>();
        for (int direction = 0; direction < 6; direction++) {
            var neighbor = scene.neighbor(tile, direction);
            int back = 1 << (direction + 3) % 6;
            // A road ends at a vehicle gate (#gates), but at a block's facade.
            if (heights[direction] > 0 || neighbor == null
                  || ((neighbor.railBed() | (block ? neighbor.roadExits() : 0)) & back) == 0
                  || !block && (neighbor.roadExits() & back) != 0) {
                continue;
            }
            float[] side = side(direction);
            // In front of a block's facade, else on the plinth inside its edge.
            float along = side[2] - SETBACK - (block ? 0 : bounds.max.y);
            float z = (neighbor.roadExits() & back) != 0 ? road(tile, neighbor) : top;
            var airlock = new Gear("airlock", side[0] * along, side[1] * along, z, 60 * direction);
            if (blocks || fits(kit, airlock, base, domes)) { result.add(airlock); }
        }
        return result;
    }

    /**
     * A vehicle gate at each closed hexside a road arrives at (a road meets a closed hexside square at its middle,
     * BoardRoad#layout): its door's x and y about the hex centre, just inside the hexside where the road ends, the way it
     * faces and its floor, at the road's own level.
     */
    private static List<Gate> gates(BoardScene scene, BoardScene.Tile tile, Float[] reach) {
        List<Gate> result = new ArrayList<>();
        for (int direction = 0; direction < 6; direction++) {
            var neighbor = scene.neighbor(tile, direction);
            if (reach[direction] > 0 || neighbor == null || (neighbor.roadExits() & 1 << (direction + 3) % 6) == 0) {
                continue;
            }
            float[] side = side(direction);
            // Its door's frame and lintel stand out of its face, inside the hexside.
            float along = side[2] - 2.6f;
            result.add(new Gate(side[0] * along, side[1] * along, side[0], side[1], road(tile, neighbor)));
        }
        return result;
    }

    /** The level of the road arriving from {@code neighbor}: a colony slab road's deck (GpuRoads#SLAB_RISE), else its ground. */
    private static float road(BoardScene.Tile tile, BoardScene.Tile neighbor) {
        return Math.max(0, (GpuRoads.slabs(neighbor, false) ? GpuRoads.SLAB_RISE : 0)
              + (neighbor.elevation() - tile.elevation()) * LEVEL);
    }

    private static boolean inside(List<float[]> area, float x, float y) {
        for (int i = 0; i < area.size(); i++) {
            float[] a = area.get(i), b = area.get((i + 1) % area.size());
            if ((b[0] - a[0]) * (y - a[1]) - (b[1] - a[1]) * (x - a[0]) < 0) { return false; }
        }
        return true;
    }

    /** The plants of a biodome's garden: grown trees, as woods have them, in turn by spot. */
    private static final List<String> GARDEN_TREES = List.of("vegetation/palm", "vegetation/tree-broad",
          "vegetation/orchard-round", "vegetation/palm-bent", "vegetation/willow-broad", "vegetation/orchard-spreading");
    /** A garden tree's tallest height in levels, the least worth growing, and the room it keeps from the glass above it. */
    private static final float TREE_HEIGHT = 1.5f, TREE_LEAST = .5f, TREE_CLEARANCE = 3, CROWN = .75f;

    /** A tree rooted on the garden deck, in the same local model coordinates as the glass. */
    record GardenTree(String species, float x, float y, float z, float rotation, float height) { }

    /** Loose groves on the lawns, each tree as tall as the glass over it leaves room for. */
    static List<GardenTree> gardenTrees(Coords at, Layout layout) {
        if (layout.annex()) { return List.of(); }
        List<GardenTree> result = new ArrayList<>();
        var random = new SplittableRandom(at.getX() * 19_349_663L ^ at.getY() * 83_492_791L);
        var hex = hex();
        for (Dome dome : layout.domes()) {
            var plots = plots(layout.design(), dome);
            for (float gridX = -WIDTH / 2; gridX < WIDTH / 2; gridX += 13) {
                for (float gridY = -HEIGHT / 2; gridY < HEIGHT / 2; gridY += 13) {
                    float x = gridX + random.nextFloat() * 11, y = gridY + random.nextFloat() * 11;
                    float share = .7f + random.nextFloat() * .3f, turn = random.nextFloat() * 360;
                    String species = GARDEN_TREES.get(random.nextInt(GARDEN_TREES.size()));
                    // Loose groves with open turf between.
                    float px = x - dome.x(), py = y - dome.y();
                    double grove = Math.sin(px * .11 + dome.seed() % 7) + Math.sin(py * .13 + px * .05) + random.nextFloat() - .5;
                    if (grove < .4 || !owns(hex, x, y) || plots.stream().noneMatch(plot -> plot.plants(px, py))) { continue; }
                    float from = (float) Math.hypot(px, py), room = dome.glass(from) - floor(dome) - TREE_CLEARANCE;
                    float height = Math.min(TREE_HEIGHT * LEVEL * share, room);
                    // Its crown, as wide as the kinds here grow, stays under the glass too.
                    while (height >= TREE_LEAST * LEVEL && (from + CROWN * height > dome.radius() - 1
                          || dome.glass(from + CROWN * height) - floor(dome) < CROWN * height + TREE_CLEARANCE)) { height -= 1; }
                    if (height >= TREE_LEAST * LEVEL) { result.add(new GardenTree(species, x, y, floor(dome), turn, height)); }
                }
            }
        }
        return result;
    }

    /**
     * Whether the piece's footprint lies within {@code area} (convex, counter-clockwise) and outside every dome's
     * podium, against it at most.
     */
    private static boolean fits(Equipment kit, Gear gear, List<float[]> area, List<Dome> domes) {
        if (!kit.bounds().containsKey(gear.piece()) || area.isEmpty()) { return false; }
        for (float[] corner : footprint(kit, gear)) {
            if (!inside(area, corner[0], corner[1])) { return false; }
            for (Dome dome : domes) {
                if (Math.hypot(corner[0] - dome.x(), corner[1] - dome.y()) < dome.podium() * CORNER - 2) { return false; }
            }
        }
        return true;
    }

    /** The piece's footprint on the share, counter-clockwise; empty for a piece the kit lacks. */
    private static List<float[]> footprint(Equipment kit, Gear gear) {
        BoundingBox box = kit.bounds().get(gear.piece());
        if (box == null) { return List.of(); }
        Matrix4 frame = frame(gear);
        List<float[]> result = new ArrayList<>(4);
        for (float[] corner : new float[][] { { box.min.x, box.min.y }, { box.max.x, box.min.y }, { box.max.x, box.max.y },
              { box.min.x, box.max.y } }) {
            var point = new Vector3(corner[0], corner[1], 0).mul(frame);
            result.add(new float[] { point.x, point.y });
        }
        return result;
    }

    /** The piece's placement: turned to its hexside, at its origin. */
    static Matrix4 frame(Gear gear) {
        // Clockwise about the up axis, as ConnectedKit#placement turns sixths.
        double turn = Math.toRadians(-gear.angle());
        Matrix4 frame = new Matrix4();
        frame.val[Matrix4.M00] = (float) Math.cos(turn);
        frame.val[Matrix4.M01] = (float) -Math.sin(turn);
        frame.val[Matrix4.M10] = (float) Math.sin(turn);
        frame.val[Matrix4.M11] = (float) Math.cos(turn);
        frame.val[Matrix4.M23] = gear.z();
        frame.scale(gear.scale(), gear.scale(), gear.scale());
        frame.val[Matrix4.M03] = gear.x();
        frame.val[Matrix4.M13] = gear.y();
        return frame;
    }

    /**
     * The building {@code tile} belongs to: the hexes of the same design joined by exits that connect back, plus the
     * hexes they name that hold no structure any more (collapsed), which still shape the fit.
     */
    static List<Member> group(BoardScene scene, BoardScene.Tile tile, String asset) {
        Map<Coords, Member> members = new LinkedHashMap<>();
        var open = new ArrayDeque<BoardScene.Tile>();
        open.add(tile);
        members.put(tile.coords(), member(scene, tile, false));
        while (!open.isEmpty()) {
            var at = open.poll();
            for (int direction = 0; direction < 6; direction++) {
                if ((at.cover().exits() & 1 << direction) == 0) { continue; }
                var next = scene.neighbor(at, direction);
                if (next == null || members.containsKey(next.coords())) { continue; }
                if (next.cover().structure() == 0) {
                    members.put(next.coords(), member(scene, next, true));
                } else if (ConnectedKit.back(scene, at, direction)
                      && next.features().stream().anyMatch(feature -> feature.asset().equals(asset))) {
                    members.put(next.coords(), member(scene, next, false));
                    open.add(next);
                }
            }
        }
        return List.copyOf(members.values());
    }

    /** The hexes of the dome {@code tile} is part of, which one fit shapes together; none for any other hex. */
    static List<Coords> domed(BoardScene scene, BoardScene.Tile tile) {
        for (var feature : tile.features()) {
            if (supports(feature.asset())) {
                return group(scene, tile, feature.asset()).stream().map(Member::coords).toList();
            }
        }
        return List.of();
    }

    private static Member member(BoardScene scene, BoardScene.Tile tile, boolean ghost) {
        int open = 0, roads = 0;
        for (int direction = 0; direction < 6; direction++) {
            var next = scene.neighbor(tile, direction);
            if (next == null) { continue; }
            if (next.elevation() == tile.elevation() && next.cover().structure() == 0 && !next.liquid().present()) { open |= 1 << direction; }
            if (((next.roadExits() | next.railBed()) & 1 << (direction + 3) % 6) != 0) { roads |= 1 << direction; }
        }
        return new Member(tile.coords(), tile.elevation(), tile.elevation() + Math.max(1, tile.cover().height()), ghost,
              ghost ? 63 : tile.cover().exits(), open, roads);
    }

    /**
     * What every hex of one building shares: its domes, corridors and roofs, each derived once. A building can hold a
     * thousand hexes, and a hex's layout reads its neighbours' corridors and the whole roof above them.
     */
    private static final class Building {
        /** A captured board's buildings by hex, dropped with its tiles. */
        private record Snapshot(WeakReference<List<BoardScene.Tile>> tiles, Map<Coords, Building> buildings) { }

        /** The boards kept: the shown one and, while an edit or a collapse is prepared, the one before and its ground. */
        private static final int SNAPSHOTS = 4;
        private static final Deque<Snapshot> RECENT = new ArrayDeque<>();

        final String asset;
        /** Its standing hexes. */
        final Set<Coords> members;
        /** Whether its roofs stay clean ({@link megamek.common.board.HexAppearance#CLEAN_ROOF}). */
        final boolean clean;
        final List<Fit> fits;
        final Set<Coords> routed;
        /** The hexes its domes' wings stand on, by dome. */
        final Map<Coords, Integer> winged;
        final List<Bulk> bulks;
        /** Its whole outline on the ground, corridors and podiums together. */
        final List<List<float[]>> outside;
        private final List<Member> group;
        private final List<Span> spans;
        private final List<List<Float>> entrances;
        private final List<List<Wing>> wings;
        private final Map<Coords, List<Corridor>> corridors = new ConcurrentHashMap<>();
        private final Map<Coords, List<Share>> shares = new ConcurrentHashMap<>();
        private final Map<Coords, List<Facade>> facades = new ConcurrentHashMap<>();
        private final Map<Coords, List<Tunnel>> tunnels = new ConcurrentHashMap<>();
        private final Map<Coords, List<float[]>> grounds = new ConcurrentHashMap<>();
        private final Map<Float, RoofTier> roofs = new ConcurrentHashMap<>();
        private final Map<Integer, List<List<Float>>> pierFeet = new ConcurrentHashMap<>();
        private final Map<Integer, List<Gear>> fittings = new ConcurrentHashMap<>();

        private Building(BoardScene scene, BoardScene.Tile tile, String asset) {
            this.asset = asset;
            // In board order, so that the result does not depend on the hex that asked first.
            group = group(scene, tile, asset).stream().sorted(Comparator.comparingInt((Member member) -> member.coords().getX())
                  .thenComparingInt(member -> member.coords().getY())).toList();
            members = group.stream().filter(member -> !member.ghost()).map(Member::coords)
                  .collect(java.util.stream.Collectors.toCollection(java.util.LinkedHashSet::new));
            clean = megamek.common.board.HexAppearance.cleanRoof(scene.tile(group.getFirst().coords()).appearance());
            fits = fits(group);
            winged = winged(group, fits);
            wings = BoardMultiHexBuilding.wings(group, fits, winged);
            bulks = new ArrayList<>();
            for (int at = 0; at < fits.size(); at++) {
                Fit fit = fits.get(at);
                bulks.add(new Bulk(podiumOutline(fit), fit.base() * LEVEL + fit.ring()));
                for (Wing wing : wings.get(at)) { bulks.add(new Bulk(wing.about(fit.x(), fit.y()), fit.base() * LEVEL + PLINTH + wing.top())); }
            }
            routed = routed(scene, group, fits, winged.keySet(), asset);
            spans = spans(links(scene, group, fits, winged, routed, asset), group, bulks, routed);
            entrances = BoardMultiHexBuilding.entrances(scene, group, fits, asset, routed, winged.keySet());
            List<Area> footprint = new ArrayList<>();
            for (Span span : spans) { footprint.add(span.footprint()); }
            for (Bulk bulk : bulks) { footprint.add(area(bulk.outline())); }
            outside = boundaries(union(footprint));
        }

        static Building of(BoardScene scene, BoardScene.Tile tile, String asset) {
            Map<Coords, Building> buildings = buildings(scene.tiles());
            synchronized (buildings) {
                Building found = buildings.get(tile.coords());
                if (found == null || !found.asset.equals(asset)) {
                    found = new Building(scene, tile, asset);
                    for (Coords member : found.members) { buildings.put(member, found); }
                }
                return found;
            }
        }

        private static Map<Coords, Building> buildings(List<BoardScene.Tile> tiles) {
            synchronized (RECENT) {
                RECENT.removeIf(kept -> kept.tiles().get() == null);
                for (Snapshot kept : RECENT) { if (kept.tiles().get() == tiles) { return kept.buildings(); } }
                if (RECENT.size() == SNAPSHOTS) { RECENT.removeFirst(); }
                RECENT.add(new Snapshot(new WeakReference<>(tiles), new HashMap<>()));
                return RECENT.getLast().buildings();
            }
        }

        List<Corridor> corridors(BoardScene.Tile tile) {
            return corridors.computeIfAbsent(tile.coords(), at ->
                  BoardMultiHexBuilding.corridors(tile, spans, !annex(fits, at) || winged.containsKey(at)));
        }

        List<Share> shares(BoardScene scene, BoardScene.Tile tile) {
            return shares.computeIfAbsent(tile.coords(), at -> {
                var reach = connections(scene, tile, asset, Math.max(1, tile.cover().height()), members);
                return corridors(tile).stream().map(corridor -> {
                    var openings = openings(scene, tile, corridor, this, reach);
                    return new Share(corridor, openings, facadeArea(corridor, openings, corridor.top(), centre(at)));
                }).toList();
            });
        }

        /** How far down {@code tile}'s corridors reach. */
        float foot(BoardScene.Tile tile) {
            return Math.min(BoardMultiHexBuilding.plinth(fits, routed, tile), Math.max(1, tile.cover().height()) * LEVEL - 3);
        }

        /** The corners of {@code tile}'s shares, in their order. Its neighbours read them too. */
        List<Facade> facades(BoardScene scene, BoardScene.Tile tile) {
            return facades.computeIfAbsent(tile.coords(), at -> shares(scene, tile).stream().map(own ->
                  corridorCorners(scene, tile, own, this, foot(tile), roof(scene, tile, own.corridor().top()))).toList());
        }

        /** {@code tile}'s corridors as drawn. Its machines, ground cover and picks each ask for them. */
        List<Tunnel> tunnels(BoardScene scene, BoardScene.Tile tile) {
            return tunnels.computeIfAbsent(tile.coords(), at -> BoardMultiHexBuilding.tunnels(scene, tile, this));
        }

        /** The roof {@code top} above {@code tile}'s ground. */
        RoofTier roof(BoardScene scene, BoardScene.Tile tile, float top) {
            return roofs.computeIfAbsent(top + tile.elevation() * LEVEL, level -> roofTier(scene, this, level));
        }

        /** What {@code tile} draws of the domes and wings ({@link Layout#ground}). */
        List<float[]> ground(BoardScene.Tile tile) {
            return grounds.computeIfAbsent(tile.coords(), at -> {
                Map<Coords, Member> all = new HashMap<>();
                for (Member member : group) { if (member.coords().distance(at) <= 2) { all.put(member.coords(), member); } }
                return BoardMultiHexBuilding.ground(all.get(at), all);
            });
        }

        List<Gear> fittings(Design design, int index, Dome dome) {
            return fittings.computeIfAbsent(index, missing -> BoardMultiHexBuilding.fittings(design, dome, clean));
        }

        /** The roofs a pier can stand on: corridors and wings. */
        private List<Span> roofs() {
            List<Span> roofs = new ArrayList<>(spans);
            for (int at = 0; at < fits.size(); at++) {
                for (Wing wing : wings.get(at)) {
                    roofs.add(new Span(area(wing.about(fits.get(at).x(), fits.get(at).y())), fits.get(at).base() * LEVEL + PLINTH + wing.top()));
                }
            }
            return roofs;
        }

        List<Dome> domes(BoardScene.Tile tile) {
            return BoardMultiHexBuilding.domes(fits, tile.coords(), tile.elevation(), entrances, wings,
                  pierFeet.computeIfAbsent(tile.elevation(), ground -> BoardMultiHexBuilding.pierFeet(fits, ground, roofs(), group)));
        }
    }

    /**
     * Broad clusters are joined triangles of hexes; a one-hex-wide chain between them is a corridor, not part of
     * either dome's fit. A lone hex still gets a dome, as does a raised peak in a narrow run. Everything is derived
     * from the current connections and heights, including boards made before the editor had drawn connections.
     */
    static List<Fit> fits(Collection<Member> group) {
        Map<Coords, Member> members = new LinkedHashMap<>();
        group.stream().sorted(Comparator.comparingInt((Member member) -> member.coords().getX())
              .thenComparingInt(member -> member.coords().getY())).forEach(member -> members.put(member.coords(), member));
        if (members.size() <= 1) { return fitRegion(members.values(), members); }
        Map<Coords, Set<Coords>> wide = new HashMap<>();
        for (Member member : members.values()) {
            for (int direction = 0; direction < 6; direction++) {
                Member a = members.get(member.coords().translated(direction));
                Member b = members.get(member.coords().translated((direction + 1) % 6));
                if (!joined(member, a) || !joined(member, b) || !joined(a, b)) { continue; }
                for (Member vertex : List.of(member, a, b)) {
                    var neighbours = wide.computeIfAbsent(vertex.coords(), ignored -> new java.util.HashSet<>());
                    for (Member other : List.of(member, a, b)) {
                        if (vertex != other) { neighbours.add(other.coords()); }
                    }
                }
            }
        }
        Set<Coords> seen = new java.util.HashSet<>();
        List<Fit> result = new ArrayList<>();
        for (Member start : members.values()) {
            if (!wide.containsKey(start.coords()) || !seen.add(start.coords())) { continue; }
            List<Member> cluster = new ArrayList<>();
            var open = new ArrayDeque<>(List.of(start.coords()));
            while (!open.isEmpty()) {
                Coords at = open.remove(); cluster.add(members.get(at));
                for (Coords next : wide.get(at)) { if (seen.add(next)) { open.add(next); } }
            }
            if (cluster.stream().anyMatch(member -> !member.ghost())) { result.addAll(fitRegion(cluster, members)); }
        }
        // Heights can still make a tower in an otherwise narrow corridor; a level run never creates repeated domes.
        for (Member start : members.values()) {
            if (start.ghost() || !seen.add(start.coords())) { continue; }
            List<Member> peak = new ArrayList<>();
            var open = new ArrayDeque<>(List.of(start));
            boolean higher = false, lower = false;
            while (!open.isEmpty()) {
                Member at = open.remove(); peak.add(at);
                for (int direction = 0; direction < 6; direction++) {
                    Member next = members.get(at.coords().translated(direction));
                    if (!joined(at, next) || next.ghost()) { continue; }
                    higher |= next.top() > at.top() || next.top() == at.top() && wide.containsKey(next.coords());
                    lower |= next.top() < at.top();
                    if (next.top() == at.top() && !wide.containsKey(next.coords()) && seen.add(next.coords())) { open.add(next); }
                }
            }
            if (!higher && lower) { result.addAll(fitRegion(peak, members)); }
        }
        result.sort(Comparator.comparingDouble(Fit::x).thenComparingDouble(Fit::y));
        return List.copyOf(result);
    }

    private static boolean joined(Member first, Member second) {
        if (first == null || second == null || first.coords().distance(second.coords()) != 1) { return false; }
        int direction = first.coords().direction(second.coords());
        return (first.exits() & 1 << direction) != 0 && (second.exits() & 1 << (direction + 3) % 6) != 0;
    }

    /**
     * The domes a cluster's heights shape: one over each peak, standing hexes of one top that no standing neighbour
     * rises above. Each centres on the peak's hex centre or corner farthest from the footprint's outline (ties to the
     * one nearest the peak's middle; a collapsed hex still counts in the outline); its podium reaches as far as that
     * outline allows ({@link #limit}), shrunk in proportion where two domes' podiums would meet; its apex is the peak's top.
     * Where the glass meets the podium's roof follows the heights of the hexes it covers: the cap that best passes
     * through their tops, the podium no lower than {@link #RING_LOW} nor than the lower roofs beside it and the glass at
     * least {@link #LEAST_RISE} of its radius high.
     * The order of {@code group}, a part of the {@code building}, does not matter, so every hex of a building fits the
     * same domes. Heights are model units over the highest ground under the group.
     */
    private static List<Fit> fitRegion(Collection<Member> group, Map<Coords, Member> building) {
        List<Member> members = group.stream().sorted(Comparator.comparingInt((Member member) -> member.coords().getX())
              .thenComparingInt(member -> member.coords().getY())).toList();
        Map<Coords, Member> byCoords = new HashMap<>();
        members.forEach(member -> byCoords.put(member.coords(), member));
        List<Edge> outline = new ArrayList<>();
        int base = Integer.MIN_VALUE;
        for (Member member : members) {
            for (int direction = 0; direction < 6; direction++) {
                if (joined(member, byCoords.get(member.coords().translated(direction)))) { continue; }
                int edge = Math.floorMod(1 - direction, 6);
                Coords coords = member.coords();
                outline.add(new Edge(new float[] { HexTile.cornerX(coords, edge, WIDTH), HexTile.cornerY(coords, edge, HEIGHT),
                      HexTile.cornerX(coords, (edge + 1) % 6, WIDTH), HexTile.cornerY(coords, (edge + 1) % 6, HEIGHT) },
                      member.open(direction) ? centre(coords.translated(direction)) : null, (member.roads() & 1 << direction) != 0));
            }
            base = Math.max(base, member.elevation());
        }
        List<Member> standing = members.stream().filter(member -> !member.ghost()).toList();
        if (standing.isEmpty()) { throw new IllegalArgumentException("A building needs a standing hex"); }
        // Peaks: plateaus of one top, none of whose standing neighbours stands higher.
        Set<Coords> seen = new java.util.HashSet<>();
        List<float[]> centres = new ArrayList<>();
        for (Member first : standing) {
            if (!seen.add(first.coords())) { continue; }
            List<Member> plateau = new ArrayList<>();
            var open = new ArrayDeque<>(List.of(first));
            boolean peak = true;
            while (!open.isEmpty()) {
                var member = open.poll();
                plateau.add(member);
                for (int direction = 0; direction < 6; direction++) {
                    var next = byCoords.get(member.coords().translated(direction));
                    if (!joined(member, next) || next.ghost()) { continue; }
                    if (next.top() > member.top()) { peak = false; }
                    else if (next.top() == member.top() && seen.add(next.coords())) { open.add(next); }
                }
            }
            if (peak) { centres.add(centre(plateau, outline)); }
        }
        // Podiums that would meet shrink in proportion, leaving a walkway between.
        for (int round = 0; round < 4; round++) {
            for (int i = 0; i < centres.size(); i++) {
                for (int j = i + 1; j < centres.size(); j++) {
                    float[] a = centres.get(i), b = centres.get(j);
                    float apart = (float) Math.hypot(a[0] - b[0], a[1] - b[1]) - 4;
                    if (a[2] + b[2] > apart) {
                        float share = Math.max(0, apart) / (a[2] + b[2]);
                        a[2] *= share;
                        b[2] *= share;
                    }
                }
            }
        }
        List<Fit> result = new ArrayList<>();
        for (float[] centre : centres) {
            float podium = centre[2];
            float radius = podium * CORNER - Math.clamp(podium * PODIUM_WIDTH, PODIUM_LEAST, PODIUM_MOST);
            if (radius < MIN_DOME) { continue; }
            float apex = (centre[3] - base) * LEVEL;
            // The standing hexes this dome is nearest, within its podium: each one's top, and how far from the dome's
            // centre its own centre and its corners' middles lie.
            List<float[]> samples = new ArrayList<>();
            Set<Coords> covered = new java.util.HashSet<>();
            int lowest = Integer.MAX_VALUE;
            for (Member member : standing) {
                float x = HexTile.centerX(member.coords(), WIDTH), y = HexTile.centerY(member.coords(), HEIGHT);
                float from = (float) Math.hypot(x - centre[0], y - centre[1]);
                boolean nearest = centres.stream().noneMatch(other -> other != centre
                      && Math.hypot(x - other[0], y - other[1]) < from);
                if (!nearest || from > podium) { continue; }
                float[] sample = new float[8];
                sample[0] = (member.top() - base) * LEVEL;
                sample[1] = from;
                for (int corner = 0; corner < 6; corner++) {
                    sample[2 + corner] = (float) Math.hypot(x + HexTile.cornerOffsetX(corner, WIDTH) * .6f - centre[0],
                          y + HexTile.cornerOffsetY(corner, HEIGHT) * .6f - centre[1]);
                }
                samples.add(sample);
                covered.add(member.coords());
                lowest = Math.min(lowest, member.top());
            }
            float least = RING_LOW;
            for (Member member : building.values()) {
                if (member.ghost() || member.top() >= lowest || !beside(centre[0], centre[1], podium, centre(member.coords()))) { continue; }
                // Of the hexes outside the group those joined to nothing else: a corridor leads away.
                var linked = linked(member, building).stream().map(next -> covered.contains(next.coords())).toList();
                if (linked.contains(true) && (byCoords.containsKey(member.coords()) || !linked.contains(false))) {
                    least = Math.max(least, (member.top() - base) * LEVEL);
                }
            }
            float ring = ring(radius, apex, least, samples);
            result.add(new Fit(centre[0], centre[1], radius, base, ring, apex, frequency(radius, apex - ring), podium));
        }
        return List.copyOf(result);
    }

    /** The podium's lowest roof over its plinth; taller domes extend the podium to meet their glass. */
    static final float RING_LOW = PLINTH + 7;

    /**
     * A dome's glass, half an ellipsoid: upright at its foot on the podium's roof and level at its apex, so its height
     * falls off towards the rim as the board's levels do.
     */
    private static float glass(float radius, float ring, float apex, float from) {
        return ring + (apex - ring) * (float) Math.sqrt(Math.max(0, 1 - from * from / (radius * radius)));
    }

    /**
     * Where the glass of a dome with this foot radius and apex meets its podium's roof: the height at which the hexes'
     * mean surfaces best match their tops by least squares, a point beyond the foot taking the podium's roof; a dome
     * over its peak alone rises {@link #DOME_RISE} of its radius. {@code least}: the lowest it may lie, {@code samples}:
     * each hex's top, then its points' distances from the centre.
     */
    private static float ring(float radius, float apex, float least, List<float[]> samples) {
        // Keep the glass no taller than a hemisphere: any extra height belongs to its supporting tower.
        float low = Math.max(least, apex - radius), high = apex - radius * LEAST_RISE;
        if (high <= low) { return Math.max(RING_LOW, Math.min(apex - 1, low)); }
        if (samples.stream().allMatch(sample -> sample[0] >= apex)) {
            return Math.clamp(apex - radius * DOME_RISE, low, high);
        }
        float best = low, error = Float.POSITIVE_INFINITY;
        for (int step = 0; step <= 48; step++) {
            float ring = low + (high - low) * step / 48, sum = 0;
            for (float[] sample : samples) {
                float mean = 0;
                for (int at = 1; at < sample.length; at++) { mean += glass(radius, ring, apex, sample[at]) / (sample.length - 1); }
                sum += (mean - sample[0]) * (mean - sample[0]);
            }
            if (sum < error - EPSILON) {
                error = sum;
                best = ring;
            }
        }
        return best;
    }

    /** A building's outer hexside, the middle of the open hex beyond it, else null, and whether a road arrives over it. */
    private record Edge(float[] line, Point beyond, boolean road) { }

    /**
     * The corners' radius of the largest podium round (x, y) an outer hexside allows: {@link #DOME_MARGIN} inside it or,
     * towards an open hex, over it as far as leaves a unit there its room, and the gate before the wall of a road's
     * ({@link #gate}); but inside a side that faces (x, y) by a gate's depth, unless the building is but a hex wide.
     */
    private static float limit(float x, float y, Edge edge) {
        float[] line = edge.line();
        float within = clearance(x, y, line) - DOME_MARGIN;
        if (edge.beyond() == null) { return within; }
        float mx = (line[0] + line[2]) / 2, my = (line[1] + line[3]) / 2, apart = HEIGHT / 2;
        float nx = (edge.beyond().x() - mx) / apart, ny = (edge.beyond().y() - my) / apart;
        float over = podium(edge.beyond().x() - x, edge.beyond().y() - y) - (UNIT_ROOM + (edge.road() ? GATE_ROOM : 0)) / CORNER;
        if (Math.abs((mx - x) * ny - (my - y) * nx) > GATE_HALF) { return Math.max(within, over); }
        return Math.max(Math.min(over, podium(mx - nx * GATE_ROOM - x, my - ny * GATE_ROOM - y)), Math.min(within, HEIGHT / 2));
    }

    /**
     * A peak's dome centre: its hex centre or corner the footprint's outline leaves the most room ({@link #limit}), ties
     * to the one nearest its middle; with that room and the peak's top.
     */
    private static float[] centre(List<Member> plateau, List<Edge> outline) {
        Set<List<Float>> candidates = new TreeSet<>(Comparator.<List<Float>, Float>comparing(point -> point.get(0))
              .thenComparing(point -> point.get(1)));
        float middleX = 0, middleY = 0;
        for (Member member : plateau) {
            Coords coords = member.coords();
            middleX += HexTile.centerX(coords, WIDTH) / plateau.size();
            middleY += HexTile.centerY(coords, HEIGHT) / plateau.size();
            candidates.add(List.of(HexTile.centerX(coords, WIDTH), HexTile.centerY(coords, HEIGHT)));
            for (int corner = 0; corner < 6; corner++) {
                candidates.add(List.of(HexTile.cornerX(coords, corner, WIDTH), HexTile.cornerY(coords, corner, HEIGHT)));
            }
        }
        float bestX = 0, bestY = 0, best = -1, bestMiddle = Float.POSITIVE_INFINITY;
        for (var candidate : candidates) {
            float x = candidate.get(0), y = candidate.get(1);
            float clearance = Float.POSITIVE_INFINITY;
            for (Edge edge : outline) {
                if (distance(x, y, edge.line()) - DOME_MARGIN < clearance) { clearance = Math.min(clearance, limit(x, y, edge)); }
            }
            float middle = (x - middleX) * (x - middleX) + (y - middleY) * (y - middleY);
            if (clearance > best + EPSILON || clearance > best - EPSILON && middle < bestMiddle - EPSILON) {
                best = clearance;
                bestMiddle = middle;
                bestX = x;
                bestY = y;
            }
        }
        return new float[] { bestX, bestY, best, plateau.getFirst().top() };
    }

    private static float distance(float x, float y, float[] edge) {
        float dx = edge[2] - edge[0], dy = edge[3] - edge[1];
        float t = Math.clamp(((x - edge[0]) * dx + (y - edge[1]) * dy) / (dx * dx + dy * dy), 0, 1);
        return (float) Math.hypot(x - edge[0] - t * dx, y - edge[1] - t * dy);
    }

    /** The corners' radius of the podium round (x, y) that just touches an edge: its flat sides give it room its corners lack. */
    private static float clearance(float x, float y, float[] edge) {
        float ax = edge[0] - x, ay = edge[1] - y, bx = edge[2] - x, by = edge[3] - y;
        float result = Math.min(podium(ax, ay), podium(bx, by));
        // Between them it is least where the edge crosses the line to a corner.
        for (int corner = 0; corner < 6; corner++) {
            float ux = (float) Math.cos(BAY * (corner + .5)), uy = (float) Math.sin(BAY * (corner + .5));
            float before = ax * uy - ay * ux, after = bx * uy - by * ux;
            if (before > 0 == after > 0) { continue; }
            float share = before / (before - after);
            result = Math.min(result, (float) Math.hypot(ax + (bx - ax) * share, ay + (by - ay) * share));
        }
        return result;
    }

    /** The corners' radius of the podium whose wall passes through (x, y) from its centre. */
    private static float podium(float x, float y) {
        return (float) (Math.hypot(x, y) * Math.cos(Math.IEEEremainder(Math.atan2(y, x), BAY))) / CORNER;
    }

    /** An even frequency whose struts are about {@link #STRUT_LENGTH} long on this glass. */
    private static int frequency(float radius, float rise) {
        if (radius <= 0) { return 2; }
        // An icosahedron's edge spans 1.107 radians, here of the ellipse from the foot to the apex.
        float mean = (float) Math.sqrt((radius * radius + rise * rise) / 2);
        int frequency = Math.round(1.1071f * mean / STRUT_LENGTH / 2) * 2;
        return Math.clamp(frequency, 2, 16);
    }

    /** A share's own meshes at a level, with the placements of the models it has in common with others. */
    record Shell(RigidGlb.Data opaque, RigidGlb.Data glass, List<GeneratedMesh.Bolt> bolts, List<GeneratedMesh.Panel> panels) { }

    /** Clip a level's shell once for all that is drawn of it. Only the near one has glass. */
    static Shell shell(Layout layout, int lod) {
        var mesh = mesh(layout, lod);
        return new Shell(model(layout, lod, mesh), lod == 0 ? panes(layout, mesh) : null, mesh.bolts, mesh.panels);
    }

    /** The model the bolts with one head share, on the origin and facing up or along +x. */
    static RigidGlb.Data bolt(GeneratedMesh.Head head) {
        var mesh = new GeneratedMesh();
        bolt(mesh, new Vector3(), head.up() ? Vector3.Z : Vector3.X, head.radius());
        return painted(mesh, "bolt");
    }

    /** The model the panels of one form share at a level, the middle of its foot on the origin and facing along +x. */
    static RigidGlb.Data panel(GeneratedMesh.Form form, int lod) {
        var mesh = new GeneratedMesh(lod);
        float half = form.width() / 2;
        panel(mesh, new GeneratedMesh.Panel(new Vector3(), 0, 1, form), true);
        for (var bolt : mesh.bolts) { bolt(mesh, bolt.at(), Vector3.X, bolt.head().radius()); }
        // A wall's strips run on into the next bay's.
        for (var part : form.post() ? List.<FloatArray>of() : mesh.parts.values()) {
            int kept = 0, triangle = 3 * RigidGlb.STRIDE;
            for (int at = 0; at < part.size; at += triangle) {
                if (Math.abs(part.items[at + 4]) > .99f && Math.abs(part.items[at + 1]) > half - EPSILON) { continue; }
                System.arraycopy(part.items, at, part.items, kept, triangle);
                kept += triangle;
            }
            part.size = kept;
        }
        return painted(mesh, "panel");
    }

    /** Lay a shared panel's own triangles. {@code framed}: with the frame under a bay's window. */
    static void panel(GeneratedMesh mesh, GeneratedMesh.Panel panel, boolean framed) {
        float nx = (float) Math.cos(panel.angle()), ny = (float) Math.sin(panel.angle());
        float half = panel.form().width() * panel.stretch() / 2, low = panel.at().z, high = low + panel.form().height();
        float[] at = { panel.at().x, panel.at().y };
        if (panel.form().post()) { inset(mesh, null, at, -ny, nx, 0, low, high, 0, half); }
        else { storey(mesh, null, at, -ny, nx, -half, half, 1, low, high, framed); }
    }

    /**
     * Place a storey of a wall's bay or a post's panel, whole in the hex its middle lies in. Heights that differ by
     * rounding alone share a model, and so do widths within a twentieth, stretched to fit.
     */
    private static void panel(GeneratedMesh mesh, List<float[]> hex, boolean post, float x, float y, float tx, float ty,
          float width, float low, float high) {
        if (hex != null && !GeneratedMesh.inside(hex, x, y)) { return; }
        float shared = (float) Math.pow(1.1, Math.round(Math.log(width) / Math.log(1.1)));
        mesh.panels.add(new GeneratedMesh.Panel(new Vector3(x, y, low), (float) Math.atan2(-tx, ty), width / shared,
              new GeneratedMesh.Form(post, shared, Math.round((high - low) * 100) / 100f)));
    }

    /** The model a piece's every place shares ({@link #frame}) at a level of detail. */
    static RigidGlb.Data piece(String piece, int lod) {
        var data = new RigidGlb.Data();
        var source = equipment().lods().get(Math.min(lod, equipment().lods().size() - 1));
        ConnectedKit.materials(data, source);
        ConnectedKit.append(data, source, ConnectedKit.node(source, GeneratedKit.pieceId(source, piece)), new Matrix4(), "");
        return data;
    }

    /**
     * The hex's whole share at a level of detail as one mesh, its shared panels laid in, without its transparent
     * materials ({@link #glass}) and its gear ({@link #piece}).
     */
    static RigidGlb.Data model(Layout layout, int lod) {
        if (lod < 0 || lod >= RigidGlb.LEVELS) { throw new IllegalArgumentException("Invalid multi-hex building LOD: " + lod); }
        var mesh = mesh(layout, Math.min(lod, LODS - 1));
        for (var panel : mesh.panels) { panel(mesh, panel, true); }
        return model(layout, lod, mesh);
    }

    private static RigidGlb.Data model(Layout layout, int lod, GeneratedMesh mesh) {
        paint(mesh, ROOF, lod < LODS - 1 ? ROOF_JOINT : ROOF_FAR);
        return painted(mesh, layout + "-lod" + lod);
    }

    /** The mesh in its paint, which the building's own colour tints; glazing, lights, frames and piers keep their finish. */
    private static RigidGlb.Data painted(GeneratedMesh mesh, String name) {
        PAINT.forEach((material, shade) -> paint(mesh, material, shade));
        var data = mesh.data(name, false);
        data.buildingPaint.addAll(Set.of(PLATE, WALL, HARDWARE, ROOF));
        return data;
    }

    /**
     * The share's transparent materials ({@link GodotMaterial#blended}), drawn after everything opaque without casting
     * shadows; null without any. One level: glass panes keep their shape at every distance.
     */
    static RigidGlb.Data glass(Layout layout) { return panes(layout, mesh(layout, 0)); }

    private static RigidGlb.Data panes(Layout layout, GeneratedMesh mesh) {
        return mesh.has(true) ? mesh.data(layout + "-glass", true) : null;
    }

    private static GeneratedMesh mesh(Layout layout, int lod) {
        var mesh = new GeneratedMesh(lod);
        if (layout.block()) {
            // A footprint too narrow for any dome, or an annex without a module of its own, stands at its own height.
            shell(mesh, layout.top(), layout.blockReach());
        }
        List<float[]> ground = coordinates(layout.ground());
        for (Dome dome : layout.domes()) {
            for (Wing wing : dome.wings()) { wing(mesh, ground, dome, wing); }
            if (!reaches(dome, ground)) { continue; }
            dome(mesh, ground, layout.design(), dome, lod);
            floor(mesh, ground, layout.design(), dome);
        }
        for (Tunnel tunnel : layout.tunnels()) {
            corridorBlock(mesh, tunnel);
            for (Corner corner : tunnel.corners()) {
                // One owning facade carries the complete corner housing, including its small relief over the cut.
                float[] at = { corner.at().x(), corner.at().y() };
                if (corner.chamfer() != null) {
                    chamferPost(mesh, grown(hex(), 9), corner, tunnel.top() - BEVEL_RISE);
                } else if (corner.flat()) {
                    facadePost(mesh, grown(hex(), 6), at, -corner.normal().y(), corner.normal().x(),
                          corner.bottom(), tunnel.top() - BEVEL_RISE, 1.3f, false);
                } else {
                    cornerPost(mesh, grown(hex(), 6), at, corner.normal(), corner.side(),
                          corner.bottom(), tunnel.top() - BEVEL_RISE, corner.external());
                }
            }
        }
        // Entrances cut their own opening in the finished facade before adding their passage and fitted flanges.
        if (!layout.domes().isEmpty() || layout.annex()) { skirt(mesh, layout, lod); }
        return mesh;
    }

    private static void paint(GeneratedMesh mesh, String material, float shade) {
        FloatArray part = mesh.parts.get(material);
        if (part == null) { return; }
        for (int at = 0; at < part.size; at += RigidGlb.STRIDE) {
            for (int channel = 0; channel < 3; channel++) { part.items[at + 6 + channel] *= shade; }
        }
    }

    /** Cut the actual shell at each exposed tier; keep the lower connected floor beneath an upper corner cut. */
    private static void corridorBlock(GeneratedMesh mesh, Tunnel tunnel) {
        var outline = tunnel.outline().stream().map(point -> new float[] { point.x(), point.y() }).toList();
        Area original = area(outline), upper = new Area(original);
        for (Chamfer chamfer : tunnel.chamfers()) { upper.subtract(chamfer.removed()); }
        for (var loop : outlines(upper)) {
            var walls = corridorOutline(loop, tunnel);
            var openings = corridorOpenings(walls, tunnel);
            corridorFoundation(mesh, walls, openings, tunnel.foot(), tunnel.origin());
            block(mesh, hex(), walls, openings, tunnel);
        }
        for (Chamfer chamfer : tunnel.chamfers()) {
            if (chamfer.bottom() <= EPSILON) { continue; }
            Area fill = chamfer.removed(); fill.intersect(original);
            for (var loop : outlines(fill)) {
                var walls = corridorOutline(loop, tunnel);
                var openings = corridorOpenings(walls, tunnel);
                corridorFoundation(mesh, walls, openings, Math.min(tunnel.foot(), chamfer.bottom()), tunnel.origin());
                for (int edge = 0; edge < walls.size(); edge++) {
                    float bottom = Math.max(tunnel.foot(), openings.get(edge));
                    if (bottom >= chamfer.bottom() - EPSILON) { continue; }
                    float[] a = walls.get(edge), b = walls.get((edge + 1) % walls.size());
                    float length = (float) Math.hypot(b[0] - a[0], b[1] - a[1]);
                    float tx = (b[0] - a[0]) / length, ty = (b[1] - a[1]) / length;
                    float phase = (a[0] + tunnel.origin().x()) * tx + (a[1] + tunnel.origin().y()) * ty;
                    face(mesh, hex(), WALL, a, b, ty, -tx, bottom, chamfer.bottom(),
                          phase / WALL_REPEAT, (phase + length) / WALL_REPEAT);
                    facadeDetails(mesh, hex(), a, b, bottom, chamfer.bottom(), false, false);
                }
                var roof = walls.stream().map(p -> {
                    float[] v = deck(p[0], p[1], chamfer.bottom(), 1);
                    roofUV(v, tunnel.origin(), tunnel.lowerRoofAxes().getOrDefault(chamfer, tunnel.roofAxis())); return v;
                }).toList();
                clippedPolygon(mesh, hex(), ROOF, roof);
                roofPlates(mesh, hex(), walls, tunnel.origin(),
                      tunnel.lowerRoofAxes().getOrDefault(chamfer, tunnel.roofAxis()), chamfer.bottom());
            }
        }
    }

    /** Keep the foundation's height, with a low armored skirt and framed cladding above it. */
    private static void corridorFoundation(GeneratedMesh mesh, List<float[]> walls, List<Float> openings, float top, Point origin) {
        if (top <= EPSILON) { return; }
        float skirt = Math.min(2, top);
        clippedFlat(mesh, hex(), PIER, walls, top);
        for (int edge = 0; edge < walls.size(); edge++) {
            if (openings.get(edge) > EPSILON) { continue; }
            float[] a = walls.get(edge), b = walls.get((edge + 1) % walls.size());
            float length = (float) Math.hypot(b[0] - a[0], b[1] - a[1]);
            float tx = (b[0] - a[0]) / length, ty = (b[1] - a[1]) / length;
            float phase = (a[0] + origin.x()) * tx + (a[1] + origin.y()) * ty;
            face(mesh, hex(), PIER, a, b, ty, -tx, 0, skirt, phase / WALL_REPEAT, (phase + length) / WALL_REPEAT);
            if (top > skirt) {
                face(mesh, hex(), WALL, a, b, ty, -tx, skirt, top, phase / WALL_REPEAT, (phase + length) / WALL_REPEAT);
            }
            facadeStrip(mesh, hex(), PIER, a, tx, ty, 0, length, .25f, .5f, skirt - .3f, Math.min(top, skirt + .3f));
            for (float at = (float) Math.ceil(phase / LEVEL) * LEVEL - phase; at < length; at += LEVEL) {
                facadeStrip(mesh, hex(), PIER, a, tx, ty, Math.max(0, at - .6f), Math.min(length, at + .6f), .35f, 1.1f, 0, skirt);
            }
            for (float at = (float) Math.ceil((phase + 1) / (LEVEL / 2)) * (LEVEL / 2) - phase; at < length - 1; at += LEVEL / 2) {
                fastener(mesh, hex(), new Vector3(a[0] + tx * at + ty * .05f, a[1] + ty * at - tx * .05f, skirt * .5f),
                      new Vector3(ty, -tx, 0), .15f);
            }
        }
    }

    /** Existing shared edges retain their opening height; a new diagonal starts at its supporting lower roof. */
    private static List<float[]> corridorOutline(List<float[]> loop, Tunnel tunnel) {
        var boundary = counterClockwise(loop);
        List<float[]> result = new ArrayList<>();
        for (int edge = 0; edge < boundary.size(); edge++) {
            float[] a = boundary.get(edge), b = boundary.get((edge + 1) % boundary.size());
            result.add(a);
            float dx = b[0] - a[0], dy = b[1] - a[1], length = (float) Math.hypot(dx, dy);
            List<Float> cuts = new ArrayList<>();
            // Area can merge collinear edges, including a vertex where the neighbouring height changes.
            for (Point p : tunnel.outline()) {
                if (Line2D.ptSegDist(a[0], a[1], b[0], b[1], p.x(), p.y()) > .02) { continue; }
                float t = ((p.x() - a[0]) * dx + (p.y() - a[1]) * dy) / (length * length);
                if (t * length > .02 && (1 - t) * length > .02) { cuts.add(t); }
            }
            cuts.sort(Float::compare);
            float previous = 0;
            for (float t : cuts) {
                if ((t - previous) * length > .02) { result.add(new float[] { a[0] + dx * t, a[1] + dy * t }); }
                previous = t;
            }
        }
        return result;
    }

    /** Original segments, not their infinite supporting lines, determine each remapped opening. */
    private static List<Float> corridorOpenings(List<float[]> outline, Tunnel tunnel) {
        List<Float> result = new ArrayList<>();
        for (int edge = 0; edge < outline.size(); edge++) {
            float[] a = outline.get(edge), b = outline.get((edge + 1) % outline.size());
            float height = 0;
            for (int old = 0; old < tunnel.outline().size(); old++) {
                Point p = tunnel.outline().get(old), q = tunnel.outline().get((old + 1) % tunnel.outline().size());
                if (Line2D.ptSegDist(p.x(), p.y(), q.x(), q.y(), a[0], a[1]) < .02
                      && Line2D.ptSegDist(p.x(), p.y(), q.x(), q.y(), b[0], b[1]) < .02) {
                    height = Math.max(height, tunnel.openings().get(old));
                }
            }
            for (Chamfer cut : tunnel.chamfers()) {
                Point p = cut.a(), q = cut.b();
                if (Line2D.ptLineDist(p.x(), p.y(), q.x(), q.y(), a[0], a[1]) < .02
                      && Line2D.ptLineDist(p.x(), p.y(), q.x(), q.y(), b[0], b[1]) < .02
                      && cut.removed().intersects((a[0] + b[0]) / 2 - .02, (a[1] + b[1]) / 2 - .02, .04, .04)) {
                    height = Math.max(height, cut.bottom());
                }
            }
            result.add(height);
        }
        return List.copyOf(result);
    }

    /** Its near walls, posts, roofs and gear, for clearance: without the shallow panels on them. */
    static List<Vector3> triangles(Layout layout) {
        List<Vector3> result = new ArrayList<>();
        for (var mesh : model(layout, 0, mesh(layout, 0)).meshes) {
            for (var part : mesh.parts) {
                for (short index : part.indices) {
                    int offset = Short.toUnsignedInt(index) * RigidGlb.STRIDE;
                    result.add(new Vector3(mesh.vertices[offset], mesh.vertices[offset + 1], mesh.vertices[offset + 2]));
                }
            }
        }
        var kit = equipment();
        for (Gear gear : layout.gear()) {
            var near = kit.lods().getFirst();
            result.addAll(ConnectedKit.triangles(near, ConnectedKit.node(near, GeneratedKit.pieceId(near, gear.piece())), frame(gear)));
        }
        return result;
    }

    /** Whether a dome's podium on its plinth stands on a hex's {@code ground}. */
    private static boolean reaches(Dome dome, List<float[]> ground) {
        if (inside(ground, dome.x(), dome.y())) { return true; }
        for (int side = 0; side < ground.size(); side++) {
            float[] a = ground.get(side), b = ground.get((side + 1) % ground.size());
            if (Line2D.ptSegDist(a[0], a[1], b[0], b[1], dome.x(), dome.y()) < dome.podium() + SKIRT / CORNER) { return true; }
        }
        return false;
    }

    // ---- The plinth ----------------------------------------------------------------------------------------------------

    /** Keep the foundation inside the fitted clearance, with a hair of room at tangent hex cuts. */
    private static final float SKIRT = (DOME_MARGIN - .1f) * CORNER;

    /** The points resting on this hex's soil. A dome crosses hexes, but each plinth starts at its own ground level. */
    static List<float[]> foundation(Layout layout) {
        List<float[]> points = new ArrayList<>();
        if (layout.block()) { points.addAll(outline(closed(layout.blockReach(), 0), SETBACK)); }
        var hex = coordinates(layout.ground());
        for (Dome dome : layout.domes()) {
            for (var pad : pads(dome)) { points.addAll(GeneratedMesh.clipToHex(pad, hex)); }
        }
        for (Tunnel tunnel : layout.tunnels()) {
            for (Point p : tunnel.outline()) { points.add(new float[] { p.x(), p.y() }); }
        }
        for (Gear gear : layout.gear()) {
            if (gear.piece().equals("airlock") && gear.z() > EPSILON) {
                points.addAll(GeneratedMesh.clipToHex(airlockPad(gear), hex));
            }
        }
        return points;
    }

    /** The podium's and the wings' plinths before cutting them to each hex. */
    private static List<List<float[]>> pads(Dome dome) {
        float corner = dome.podium() + SKIRT / CORNER;
        var pads = new ArrayList<List<float[]>>();
        pads.add(podiumOutline(dome.x(), dome.y(), corner));
        for (Wing wing : dome.wings()) { pads.add(offset(wing, wing.about(dome.x(), dome.y()), -APRON)); }
        return pads;
    }

    private static List<float[]> airlockPad(Gear gear) { return grown(footprint(equipment(), gear), 2); }

    /**
     * The domes' plinth under what stands on it alone, cut to the hex, so the regolith shows between, as round a real
     * colony's buildings: a foundation round each podium (a wing brings its own) and pads under each airlock; and
     * the flexible tubes joining the airlocks to the podium or to their annex's gatehouse.
     */
    private static void skirt(GeneratedMesh mesh, Layout layout, int lod) {
        List<float[]> hex = coordinates(layout.ground());
        for (Dome dome : layout.domes()) {
            float top = dome.foot(), flat = dome.podium() * CORNER;
            if (reaches(dome, hex)) {
                var pad = pads(dome).getFirst();
                prism(mesh, hex, PLINTH_MATERIAL, pad, 0, top, pad.size());
            }
            // Each vehicle gate, in from the road's end; each airlock's tube, out of the podium square to it and bending
            // round to the airlock's back.
            var entrances = dome.entrances();
            for (int at = 0; at < entrances.size(); at += 7) {
                float x = entrances.get(at), y = entrances.get(at + 1), from = (float) Math.hypot(x, y), start = flat - 1;
                if (entrances.get(at + 5) > 0) {
                    float ux = entrances.get(at + 2), uy = entrances.get(at + 3), floor = top + entrances.get(at + 4);
                    float bx = x - ux * GATE_DEPTH, by = y - uy * GATE_DEPTH, centre = entrances.get(at + 6);
                    gate(mesh, hex, dome.x() + x, dome.y() + y, ux, uy, floor);
                    // Joined to its wing's wall, unless it stands in it, else to the podium square to it.
                    float[] building = centre > 0
                          ? door(layout, dome.x() + x - ux * centre, dome.y() + y - uy * centre, ux, uy, GATE_HALF) : ring(dome, bx, by, top);
                    if (building != null && (bx + dome.x() - building[0]) * ux + (by + dome.y() - building[1]) * uy > 0) {
                        passage(mesh, hex, building,
                              new float[] { dome.x() + bx, dome.y() + by, ux, uy, floor, floor + GATE_HEIGHT }, lod);
                    }
                    continue;
                }
                if (from <= start) { continue; }
                bellows(mesh, hex, new float[] { dome.x() + x / from * start, dome.y() + y / from * start, x / from, y / from,
                      top }, new float[] { dome.x() + x, dome.y() + y, entrances.get(at + 2), entrances.get(at + 3),
                      top + entrances.get(at + 4) }, lod, TUBE, false);
            }
        }
        for (Gate gate : layout.corridorGates()) {
            gate(mesh, hex, gate.x(), gate.y(), gate.ux(), gate.uy(), gate.floor());
            float[] door = door(layout, 0, 0, gate.ux(), gate.uy(), GATE_HALF);
            if (door != null) {
                passage(mesh, hex, door, new float[] { gate.x() - gate.ux() * GATE_DEPTH, gate.y() - gate.uy() * GATE_DEPTH,
                      gate.ux(), gate.uy(), gate.floor(), gate.floor() + GATE_HEIGHT }, lod);
            }
        }
        // Under each raised airlock; on an annex its tube bends from its gatehouse's door to it, where it stands ahead of
        // the door, else runs in from it to the gatehouse over the annex's centre.
        for (Gear gear : layout.gear()) {
            if (!gear.piece().equals("airlock")) { continue; }
            List<float[]> pad = airlockPad(gear);
            if (gear.z() > EPSILON && !pad.isEmpty()) { prism(mesh, hex, PLINTH_MATERIAL, pad, 0, gear.z(), pad.size()); }
            float from = (float) Math.hypot(gear.x(), gear.y());
            if (!layout.annex() || from <= EPSILON) { continue; }
            double facing = Math.toRadians(gear.angle());
            float[] airlock = { gear.x(), gear.y(), (float) Math.sin(facing), (float) Math.cos(facing), gear.z() };
            float[] door = door(layout, 0, 0, airlock[2], airlock[3], TUBE + 1.1f);
            if (door != null && (gear.x() - door[0]) * door[2] + (gear.y() - door[1]) * door[3] > 3) {
                bellows(mesh, hex, door, airlock, lod, TUBE, false);
            } else if (door != null) {
                bellows(mesh, hex, new float[] { 0, 0, airlock[2], airlock[3], gear.z() }, airlock, lod, TUBE, false);
            }
        }
    }

    /**
     * A vehicle gate's half width, depth and height above its floor; its door's half width and height: one vehicle at a
     * time, on half a road's width (HexTile#ROAD_HALF_WIDTH).
     */
    private static final float GATE_HALF = 12, GATE_DEPTH = 9, GATE_HEIGHT = 14, GATE_DOOR = 8, GATE_DOOR_HEIGHT = 11;

    /**
     * A vehicle gate, cut to the hex: an armored pressure hood behind its door at (x, y), facing (ux, uy) where the road ends,
     * joined to the building by its passage (#passage); in its face a pale blast door of three leaves in a dark frame, at
     * the road's level ({@code floor}), under a yellow lintel between hazard posts.
     */
    private static void gate(GeneratedMesh mesh, List<float[]> hex, float x, float y, float ux, float uy, float floor) {
        gateHousing(mesh, hex, x, y, ux, uy, floor);
        float px = -uy, py = ux, top = floor + GATE_DOOR_HEIGHT;
        // A thin fitted sill meets the road at its existing height.
        clippedBlock(mesh, hex, HARDWARE, x + ux * 1.65f, y + uy * 1.65f, px, py,
              GATE_DOOR, .55f, floor + .02f, floor + .06f);
        clippedBlock(mesh, hex, PIER, x + ux * .4f, y + uy * .4f, px, py, GATE_DOOR + 1.2f, .8f, floor, top + 1.2f);
        clippedBlock(mesh, hex, PIER, x + ux * .9f, y + uy * .9f, px, py, GATE_DOOR, .5f, floor, top);
        for (int row = 0; row < 3; row++) {
            float low = floor + row * GATE_DOOR_HEIGHT / 3 + .14f, high = floor + (row + 1) * GATE_DOOR_HEIGHT / 3 - .14f;
            for (int column = 0; column < 3; column++) {
                float across = (column - 1) * 2 * GATE_DOOR / 3, half = GATE_DOOR / 3 - .12f;
                clippedBlock(mesh, hex, HARDWARE, x + ux * 1.42f + px * across, y + uy * 1.42f + py * across,
                      px, py, half, .06f, low, high);
                for (float side : new float[] { -1, 1 }) {
                    for (float z : new float[] { low + .3f, high - .3f }) {
                        fastener(mesh, hex, new Vector3(x + ux * 1.51f + px * (across + side * (half - .3f)),
                              y + uy * 1.51f + py * (across + side * (half - .3f)), z), new Vector3(ux, uy, 0), .11f);
                    }
                }
            }
        }
        for (int leaf = 1; leaf < 3; leaf++) {
            float z = floor + GATE_DOOR_HEIGHT * leaf / 3;
            clippedBlock(mesh, hex, PIER, x + ux * 1.45f, y + uy * 1.45f, px, py, GATE_DOOR - .3f, .1f, z - .12f, z + .12f);
        }
        clippedBlock(mesh, hex, FIN_MATERIAL, x + ux * .7f, y + uy * .7f, px, py, GATE_DOOR + .2f, 1, top + 1.2f, top + 2.4f);
        for (int side = -1; side <= 1; side += 2) {
            float across = side * (GATE_DOOR + 2);
            clippedBlock(mesh, hex, FIN_MATERIAL, x + ux * .7f + px * across, y + uy * .7f + py * across, px, py, .6f, .9f,
                  floor, top);
            // Layered jambs, recessed service strips and warning feet give the gate a fitted frame rather than
            // another plain building block. All fittings face the road; the passage remains on its centreline.
            float jamb = side * (GATE_DOOR + 3.1f);
            clippedBlock(mesh, hex, PIER, x + px * jamb, y + py * jamb, px, py, .85f, 1.2f, floor, top + 1.6f);
            clippedBlock(mesh, hex, HARDWARE, x + ux * 1.24f + px * jamb, y + uy * 1.24f + py * jamb,
                  px, py, .36f, .1f, floor + .7f, top - 1.3f);
            clippedBlock(mesh, hex, LIGHT, x + ux * 1.36f + px * jamb, y + uy * 1.36f + py * jamb,
                  px, py, .26f, .05f, floor + 1, floor + 1.7f);
            for (float z : new float[] { floor + .4f, top - .2f }) {
                fastener(mesh, hex, new Vector3(x + ux * 1.4f + px * jamb, y + uy * 1.4f + py * jamb, z),
                      new Vector3(ux, uy, 0), .18f);
            }
            // The warning lintel follows the hood's clipped shoulders rather than projecting as a rectangular slab.
            float[][] warning = new float[4][];
            float[][] section = { { 8.2f, 13.4f }, { 10.6f, 11 }, { 9.4f, 10.5f }, { 7.8f, 12.2f } };
            for (int i = 0; i < section.length; i++) {
                warning[i] = vertex(x + ux * 1.71f + px * side * section[i][0],
                      y + uy * 1.71f + py * side * section[i][0], floor + section[i][1], ux, uy, 0, 1,
                      section[i][0] / 12, section[i][1] / 12);
            }
            outward(mesh, FIN_MATERIAL, hex, warning[0], warning[1], warning[2]);
            outward(mesh, FIN_MATERIAL, hex, warning[0], warning[2], warning[3]);
            float cx = x - ux * GATE_DEPTH / 2 + px * side * (GATE_HALF + .1f);
            float cy = y - uy * GATE_DEPTH / 2 + py * side * (GATE_HALF + .1f);
            clippedBlock(mesh, hex, PIER, cx, cy, ux, uy, GATE_DEPTH / 2 - 2, .15f,
                  floor + .4f, top + .3f);
            clippedBlock(mesh, hex, HARDWARE, cx + px * side * .17f, cy + py * side * .17f,
                  ux, uy, 1.35f, .07f, floor + 3.1f, top - 1.1f);
            for (float along : new float[] { -.95f, .95f }) {
                for (float z : new float[] { floor + 3.5f, top - 1.5f }) {
                    fastener(mesh, hex, new Vector3(cx + px * side * .29f + ux * along,
                          cy + py * side * .29f + uy * along, z), new Vector3(px * side, py * side, 0), .15f);
                }
            }
            for (int slat = 0; slat < 4; slat++) {
                float z = floor + .7f + slat * .45f;
                clippedBlock(mesh, hex, HARDWARE, cx + px * side * .18f, cy + py * side * .18f,
                      ux, uy, 1.8f, .05f, z, z + .1f);
            }
            for (int stripe = 0; stripe < 3; stripe++) {
                float base = floor + .2f + stripe * .65f;
                float[][] corners = new float[4][];
                for (int i = 0; i < 4; i++) {
                    float offset = i == 0 || i == 3 ? -.55f : .55f;
                    float z = base + (offset + .55f) * .6f + (i < 2 ? 0 : .22f);
                    corners[i] = vertex(x + ux * 1.62f + px * (across + offset),
                          y + uy * 1.62f + py * (across + offset), z, ux, uy, 0, 1, 0, 0);
                }
                outward(mesh, PIER, hex, corners[0], corners[1], corners[2]);
                outward(mesh, PIER, hex, corners[0], corners[2], corners[3]);
            }
        }
    }

    /** The gate has its own broad pressure hood; a building's deep roof coping would consume its entire crown. */
    private static void gateHousing(GeneratedMesh mesh, List<float[]> hex, float x, float y, float ux, float uy, float floor) {
        float top = floor + GATE_HEIGHT;
        float[][] back = pressureProfile(x - ux * GATE_DEPTH, y - uy * GATE_DEPTH, uy, -ux, GATE_HALF, top, 4.2f);
        float[][] front = pressureProfile(x + ux * .7f, y + uy * .7f, uy, -ux, GATE_HALF, top, 4.2f);
        pressureSkin(mesh, hex, back, front);
        // Both bulkheads seal the hood. The later passage cut opens only the smaller neck in the rear one.
        for (boolean rear : new boolean[] { false, true }) {
            float[][] profile = rear ? back : front;
            float offset = rear ? -GATE_DEPTH : .7f, sign = rear ? -1 : 1;
            float[] centre = vertex(x + ux * offset, y + uy * offset, floor + GATE_HEIGHT / 2,
                  ux * sign, uy * sign, 0, 1, .5f, .5f);
            for (int side = 0; side < profile.length; side++) {
                float[] a = profile[side], b = profile[(side + 1) % profile.length];
                outward(mesh, PIER, hex, centre,
                      vertex(a[0], a[1], a[2], ux * sign, uy * sign, 0, 1, side / 12f, 0),
                      vertex(b[0], b[1], b[2], ux * sign, uy * sign, 0, 1, (side + 1) / 12f, 1));
            }
        }
        for (float at : new float[] { -GATE_DEPTH + .55f, -GATE_DEPTH / 2, .15f }) {
            float half = at == -GATE_DEPTH / 2 ? .3f : .55f;
            float[][] a = pressureProfile(x + ux * (at - half), y + uy * (at - half), uy, -ux, GATE_HALF, top, 4.2f);
            float[][] b = pressureProfile(x + ux * (at + half), y + uy * (at + half), uy, -ux, GATE_HALF, top, 4.2f);
            float[][] c = pressureProfile(x + ux * (at - half), y + uy * (at - half), uy, -ux, GATE_HALF + .55f, top + .55f, 4.2f);
            float[][] d = pressureProfile(x + ux * (at + half), y + uy * (at + half), uy, -ux, GATE_HALF + .55f, top + .55f, 4.2f);
            pressureHoop(mesh, hex, a, b, c, d, true);
        }
    }

    /** Broad segmented armor panels, with shallow joints over a continuous dark pressure shell. */
    private static void pressureSkin(GeneratedMesh mesh, List<float[]> hex, float[][] start, float[][] end) {
        float across = 0;
        // Keep the material wrap centred on the crown even when the gate and building stand at different heights.
        for (int side = 0; side < start.length / 2 - 1; side++) { across -= new Vector3(start[side]).dst(new Vector3(start[side + 1])); }
        across -= new Vector3(start[start.length / 2 - 1]).dst(new Vector3(start[start.length / 2])) / 2;
        for (int side = 0; side < start.length - 1; side++) {
            Vector3 a = new Vector3(start[side]), b = new Vector3(start[side + 1]);
            Vector3 c = new Vector3(end[side + 1]), d = new Vector3(end[side]);
            passagePanel(mesh, hex, PIER, start[side], start[side + 1], end[side + 1], end[side], across);
            float width = a.dst(b), length = a.dst(d);
            int panels = side == start.length / 2 - 1 ? 3 : 1;
            Vector3 normal = new Vector3(b).sub(a).crs(new Vector3(d).sub(a)).nor();
            for (int panel = 0; panel < panels; panel++) {
                float lo = (panel + .08f / Math.max(1, width / panels)) / panels;
                float hi = (panel + 1 - .08f / Math.max(1, width / panels)) / panels;
                Vector3 p = new Vector3(a).lerp(b, lo), q = new Vector3(a).lerp(b, hi);
                Vector3 r = new Vector3(d).lerp(c, hi), s = new Vector3(d).lerp(c, lo);
                float inset = Math.min(.04f, .12f / Math.max(1, length));
                Vector3 p0 = new Vector3(p).lerp(s, inset).mulAdd(normal, .04f);
                Vector3 q0 = new Vector3(q).lerp(r, inset).mulAdd(normal, .04f);
                Vector3 r0 = new Vector3(r).lerp(q, inset).mulAdd(normal, .04f);
                Vector3 s0 = new Vector3(s).lerp(p, inset).mulAdd(normal, .04f);
                passagePanel(mesh, hex, HARDWARE, new float[] { p0.x, p0.y, p0.z }, new float[] { q0.x, q0.y, q0.z },
                      new float[] { r0.x, r0.y, r0.z }, new float[] { s0.x, s0.y, s0.z }, across + lo * width);
            }
            across += width;
        }
    }

    /** The wall of a wing or a corridor reached from (x, y), its hex's centre, on the way to an entrance. */
    private static float[] door(Layout layout, float x, float y, float ux, float uy, float half) {
        if (!inside(hex(), x, y)) { return null; }
        List<float[]> owner = null;
        float foot = 0, top = 0, nearest = Float.POSITIVE_INFINITY;
        for (Tunnel tunnel : layout.tunnels()) {
            var outline = coordinates(tunnel.outline());
            float distance = wall(outline, edge -> tunnel.openings().get(edge) < tunnel.top() - EPSILON, x, y, ux, uy);
            if (distance < nearest) { nearest = distance; owner = outline; foot = tunnel.foot(); top = tunnel.top() - BEVEL_RISE; }
        }
        for (Dome dome : layout.domes()) {
            for (Wing wing : dome.wings()) {
                var outline = wing.about(dome.x(), dome.y());
                float distance = wall(outline, wing::wall, x, y, ux, uy);
                if (distance < nearest) { nearest = distance; owner = outline; foot = dome.foot(); top = dome.foot() + wing.top() - BEVEL_RISE; }
            }
        }
        if (owner == null) { return null; }
        // Stay on the gate's centreline, including a corner entry. Recess the whole mouth into the footprint;
        // the passage cuts both intersected walls to its own profile instead of bending towards one of them.
        Area footprint = area(owner);
        for (int step = 0; step <= Math.ceil(nearest); step++) {
            float distance = Math.max(0, nearest - step), px = x + ux * distance, py = y + uy * distance;
            float ax = px - uy * half, ay = py + ux * half, bx = px + uy * half, by = py - ux * half;
            Area collar = area(List.of(new float[] { ax, ay }, new float[] { bx, by },
                  new float[] { bx - ux, by - uy }, new float[] { ax - ux, ay - uy }));
            collar.subtract(footprint);
            if (collar.isEmpty()) {
                return new float[] { px, py, ux, uy, foot, Math.min(top, foot + GATE_DOOR_HEIGHT) };
            }
        }
        return null;
    }

    /** How far from (x, y) along (ux, uy) the nearest wall of an outline lies. */
    private static float wall(List<float[]> outline, IntPredicate wall, float x, float y, float ux, float uy) {
        float nearest = Float.POSITIVE_INFINITY;
        for (int edge = 0; edge < outline.size(); edge++) {
            float[] a = outline.get(edge), b = outline.get((edge + 1) % outline.size());
            float dx = b[0] - a[0], dy = b[1] - a[1], cross = ux * dy - uy * dx;
            if (Math.abs(cross) < EPSILON || !wall.test(edge)) { continue; }
            float distance = ((a[0] - x) * dy - (a[1] - y) * dx) / cross, along = ((a[0] - x) * uy - (a[1] - y) * ux) / cross;
            if (distance >= 0 && along >= 0 && along <= 1) { nearest = Math.min(nearest, distance); }
        }
        return nearest;
    }

    /**
     * Where a passage to (bx, by) about the dome's centre leaves its podium, square to it, as {@link #bellows} takes it,
     * at the gate's height.
     */
    private static float[] ring(Dome dome, float bx, float by, float floor) {
        float from = (float) Math.hypot(bx, by), start = dome.podium() * CORNER - 1;
        if (from <= start + 1) { return null; }
        float ux = bx / from, uy = by / from;
        return new float[] { dome.x() + ux * start, dome.y() + uy * start, ux, uy, floor, floor + GATE_DOOR_HEIGHT };
    }

    /** The height above its floor a bending passage's arched roof springs from (#arch). */
    private static final float SPRING = 6;

    /**
     * A rigid pressure passage. Corresponding points of its two rounded rectangular mouths are lofted directly,
     * keeping short angled connections full-width instead of folding a wide tube around a tight centreline.
     */
    private static void passage(GeneratedMesh mesh, List<float[]> hex, float[] from, float[] to, int lod) {
        float length = (float) Math.hypot(to[0] - from[0], to[1] - from[1]);
        if (length < 1.5f) { return; }
        float[][] start = passageProfile(from, to, 0, 0), end = passageProfile(from, to, 1, 0);
        passageOpening(mesh, start, end, from, to);
        pressureSkin(mesh, hex, start, end);
        // Heavy fitted end flanges and a few widely spaced structural hoops, never an accordion skin.
        int bays = Math.max(2, Math.round((length + GATE_HALF / 2 + 2) / 8));
        for (int rib = 0; rib <= bays; rib++) {
            float centre = (float) rib / bays;
            float half = (rib == 0 || rib == bays ? .75f : .38f) / (length + GATE_HALF / 2 + 2);
            float lo = Math.max(0, centre - half), hi = Math.min(1, centre + half);
            float[][] a = passageProfile(from, to, lo, 0), b = passageProfile(from, to, hi, 0);
            float[][] c = passageProfile(from, to, lo, .55f), d = passageProfile(from, to, hi, .55f);
            pressureHoop(mesh, hex, a, b, c, d, lod == 0);
        }
    }

    /** Fitted pressure-shell hoop with bolted clamp shoes, shared by the neck and gate housing. */
    private static void pressureHoop(GeneratedMesh mesh, List<float[]> hex, float[][] a, float[][] b,
          float[][] c, float[][] d, boolean detailed) {
        // From far a hoop is its outer band; from farthest none.
        if (mesh.lod == LODS - 1) { return; }
        float run = 0;
        for (int side = 0; side < a.length - 1; side++) {
            passagePanel(mesh, hex, PIER, c[side], c[side + 1], d[side + 1], d[side], run);
            if (mesh.lod == 0) {
                passagePanel(mesh, hex, PIER, a[side], a[side + 1], c[side + 1], c[side], run);
                passagePanel(mesh, hex, PIER, d[side], d[side + 1], b[side + 1], b[side], run);
            }
            run += new Vector3(c[side]).dst(new Vector3(c[side + 1]));
        }
        if (detailed) {
            for (int side : new int[] { 2, 5, 6, 7, 10 }) {
                Vector3 across = new Vector3(c[side + 1]).sub(new Vector3(c[side])).nor();
                Vector3 along = new Vector3(d[side]).sub(new Vector3(c[side])).nor();
                Vector3 normal = new Vector3(across).crs(along).nor();
                Vector3 centre = new Vector3(c[side]).add(new Vector3(c[side + 1]))
                      .add(new Vector3(d[side])).add(new Vector3(d[side + 1])).scl(.25f).mulAdd(normal, .08f);
                surfacePlate(mesh, hex, HARDWARE, centre, across, along, .5f, .32f);
                fastener(mesh, hex, new Vector3(centre).mulAdd(normal, .025f), normal, .14f);
            }
        }
    }

    /** Broad flat roof, rounded shoulders and vertical walls, recessed into both buildings under their caps. */
    private static float[][] passageProfile(float[] from, float[] to, float t, float relief) {
        float recess = GATE_HALF / 2;
        float sx = from[0] - from[2] * recess, sy = from[1] - from[3] * recess;
        float ex = to[0] + to[2] * 2, ey = to[1] + to[3] * 2;
        float sign = from[2] * to[2] + from[3] * to[3] < 0 ? -1 : 1;
        // Do not normalise the interpolated axes: that would bow the inner wall into the usable passage.
        float ax = from[3] * (1 - t) + to[3] * sign * t, ay = -from[2] * (1 - t) - to[2] * sign * t;
        float x = sx + (ex - sx) * t, y = sy + (ey - sy) * t;
        float top = from[5] * (1 - t) + (to[5] - BEVEL_RISE) * t + relief;
        float half = GATE_HALF - 1.5f + relief, shoulder = Math.min(6, top * .4f);
        return pressureProfile(x, y, ax, ay, half, top, shoulder);
    }

    private static float[][] pressureProfile(float x, float y, float ax, float ay, float half, float top, float shoulder) {
        int steps = 5;
        List<float[]> result = new ArrayList<>(2 * steps + 4);
        result.add(new float[] { x - ax * half, y - ay * half, 0 });
        for (int corner = 0; corner <= steps; corner++) {
            double angle = Math.PI / 2 * corner / steps;
            float out = -half + shoulder * (1 - (float) Math.cos(angle));
            result.add(new float[] { x + ax * out, y + ay * out, top - shoulder + shoulder * (float) Math.sin(angle) });
        }
        for (int corner = 0; corner <= steps; corner++) {
            double angle = Math.PI / 2 * corner / steps;
            float out = half - shoulder + shoulder * (float) Math.sin(angle);
            result.add(new float[] { x + ax * out, y + ay * out, top - shoulder + shoulder * (float) Math.cos(angle) });
        }
        result.add(new float[] { x + ax * half, y + ay * half, 0 });
        return result.toArray(float[][]::new);
    }

    /** A rigid plate with physical texture distances and a normal derived from the plate, including sloping roofs. */
    private static void passagePanel(GeneratedMesh mesh, List<float[]> hex, String material, float[] a, float[] b,
          float[] c, float[] d, float across) {
        Vector3 origin = new Vector3(a), u = new Vector3(d).sub(origin).nor();
        Vector3 v = new Vector3(b).sub(origin), normal = new Vector3(v).crs(u).nor();
        if (normal.isZero(.0001f)) { return; }
        v.set(u).crs(normal).nor();
        float[][] vertices = new float[4][];
        float[][] points = { a, b, c, d };
        for (int i = 0; i < 4; i++) {
            float[] p = points[i]; Vector3 delta = new Vector3(p).sub(origin);
            float du = delta.dot(u) / (2 * PASSAGE_REPEAT), dv = (across + delta.dot(v)) / PASSAGE_REPEAT;
            if (material.equals(WALL)) { du = delta.dot(u) / LEVEL; dv = -p[2] / WALL_REPEAT; }
            vertices[i] = vertex(p[0], p[1], p[2], normal.x, normal.y, normal.z, contact(p[2]), du, dv);
        }
        outward(mesh, material, hex, vertices[0], vertices[1], vertices[2]);
        outward(mesh, material, hex, vertices[0], vertices[2], vertices[3]);
    }

    /** Cut the passage's volume out of the facade, including windows, floor bands and inset panel details. */
    private static void passageOpening(GeneratedMesh mesh, float[][] start, float[][] end, float[] from, float[] to) {
        List<float[]> planes = new ArrayList<>();
        planes.add(new float[] { -from[2], -from[3], 0, -from[2] * start[0][0] - from[3] * start[0][1] });
        planes.add(new float[] { to[2], to[3], 0, to[2] * end[0][0] + to[3] * end[0][1] });
        planes.add(new float[] { 0, 0, -1, .01f });
        var bounds = new BoundingBox();
        for (int i = 0; i < start.length; i++) { bounds.ext(new Vector3(start[i])); bounds.ext(new Vector3(end[i])); }
        for (int i = 0; i < start.length - 1; i++) {
            Vector3 a = new Vector3(start[i]), b = new Vector3(start[i + 1]), c = new Vector3(end[i + 1]), d = new Vector3(end[i]);
            Vector3 n = new Vector3(b).sub(a).crs(new Vector3(d).sub(a)).nor();
            planes.add(new float[] { n.x, n.y, n.z, n.dot(a) });
            n.set(c).sub(b).crs(new Vector3(d).sub(b)).nor();
            planes.add(new float[] { n.x, n.y, n.z, n.dot(b) });
        }
        // A panel it meets is cut as part of this wall, without the frame under its window: that stands whole or not at all.
        mesh.panels.removeIf(panel -> {
            float nx = (float) Math.cos(panel.angle()), ny = (float) Math.sin(panel.angle());
            float half = panel.form().width() * panel.stretch() / 2;
            for (float[] plane : planes) {
                float nearest = plane[0] * panel.at().x + plane[1] * panel.at().y + plane[2] * panel.at().z
                      - Math.abs(plane[1] * nx - plane[0] * ny) * half + Math.min(0, plane[2] * panel.form().height())
                      + Math.min(0, (plane[0] * nx + plane[1] * ny) * 1.1f);
                if (nearest >= plane[3]) { return false; }
            }
            panel(mesh, panel, false);
            return true;
        });
        for (var entry : mesh.parts.entrySet()) {
            FloatArray source = entry.getValue(), result = new FloatArray();
            for (int at = 0; at < source.size; at += 3 * RigidGlb.STRIDE) {
                List<float[]> polygon = new ArrayList<>(3);
                BoundingBox triangle = new BoundingBox();
                for (int corner = 0; corner < 3; corner++) {
                    float[] v = new float[RigidGlb.STRIDE];
                    System.arraycopy(source.items, at + corner * RigidGlb.STRIDE, v, 0, v.length);
                    polygon.add(v); triangle.ext(new Vector3(v[0], v[1], v[2]));
                }
                if (!bounds.intersects(triangle)) {
                    result.addAll(source.items, at, 3 * RigidGlb.STRIDE); continue;
                }
                // Each outside piece is disjoint; only what remains inside all planes is the removed opening.
                for (float[] plane : planes) {
                    List<float[]> outside = passageClip(polygon, plane, true);
                    for (int i = 1; i < outside.size() - 1; i++) {
                        result.addAll(outside.getFirst()); result.addAll(outside.get(i)); result.addAll(outside.get(i + 1));
                    }
                    polygon = passageClip(polygon, plane, false);
                    if (polygon.isEmpty()) { break; }
                }
            }
            entry.setValue(result);
        }
        // A surface the opening took whole (a far level's last lamp in it) leaves no empty part, which no mesh can draw.
        mesh.parts.values().removeIf(part -> part.size == 0);
        mesh.bolts.removeIf(bolt -> planes.stream().allMatch(plane ->
              plane[0] * bolt.at().x + plane[1] * bolt.at().y + plane[2] * bolt.at().z <= plane[3]));
    }

    /** Clip a facade triangle against a passage plane, interpolating positions, normals, colour and UVs together. */
    private static List<float[]> passageClip(List<float[]> polygon, float[] plane, boolean outside) {
        List<float[]> result = new ArrayList<>();
        float sign = outside ? -1 : 1;
        for (int i = 0; i < polygon.size(); i++) {
            float[] a = polygon.get(i), b = polygon.get((i + 1) % polygon.size());
            float da = sign * (plane[0] * a[0] + plane[1] * a[1] + plane[2] * a[2] - plane[3]);
            float db = sign * (plane[0] * b[0] + plane[1] * b[1] + plane[2] * b[2] - plane[3]);
            if (da <= 0) { result.add(a); }
            if (da < 0 != db < 0 && da != 0 && db != 0) {
                float share = da / (da - db); float[] v = new float[a.length];
                for (int k = 0; k < v.length; k++) { v[k] = a[k] + (b[k] - a[k]) * share; }
                Vector3 n = new Vector3(v[3], v[4], v[5]).nor(); v[3] = n.x; v[4] = n.y; v[5] = n.z;
                result.add(v);
            }
        }
        return result.size() < 3 ? List.of() : result;
    }

    /** An airlock's tube's radius and its ribs' depth and pitch: a flexible duct a little narrower than an airlock. */
    private static final float TUBE = 5, RIB = .5f, PITCH = 2;

    /**
     * A flexible pressurised tube, cut to the hex: a ribbed duct on a curve from {@code from} to {@code to} (each x, y,
     * the way the tube runs there, and its floor), {@code radius} round, heavy collars at its ends, saddles under it down
     * to the ground; or ({@code tunnel}) a ribbed tunnel {@code radius} either side, its walls on the ground and its
     * roof arched over them (#arch).
     */
    private static void bellows(GeneratedMesh mesh, List<float[]> hex, float[] from, float[] to, int lod, float radius,
          boolean tunnel) {
        float chord = (float) Math.hypot(to[0] - from[0], to[1] - from[1]), reach = chord * .4f;
        if (chord < 3) { return; }
        // A cubic curve leaving and arriving along the given ways, measured finely for even ribs.
        float[][] curve = { { from[0], from[1] }, { from[0] + from[2] * reach, from[1] + from[3] * reach },
              { to[0] - to[2] * reach, to[1] - to[3] * reach }, { to[0], to[1] } };
        int samples = 64;
        float[] lengths = new float[samples + 1];
        float[] last = point(curve, 0), previous = tangent(curve, 0);
        float bend = 0;
        for (int sample = 1; sample <= samples; sample++) {
            float[] next = point(curve, (float) sample / samples);
            float[] direction = tangent(curve, (float) sample / samples);
            float distance = (float) Math.hypot(next[0] - last[0], next[1] - last[1]);
            lengths[sample] = lengths[sample - 1] + distance;
            float turn = (float) Math.atan2(previous[0] * direction[1] - previous[1] * direction[0],
                  previous[0] * direction[0] + previous[1] * direction[1]);
            bend = Math.max(bend, Math.abs(turn) / Math.max(EPSILON, distance));
            last = next;
            previous = direction;
        }
        // A short, wide elbow cannot follow its centreline without folding its inner wall. Loft corresponding
        // points of the two openings instead: a gradual transition that keeps both collars and the passage open.
        boolean loft = bend * (radius + 1.1f) > .8f;
        float total = loft ? chord : lengths[samples];
        float endSign = from[2] * to[2] + from[3] * to[3] < 0 ? -1 : 1;
        int stations = Math.max(6, Math.round(total / (PITCH / 2)) + 1);
        // Round its ring, or its arch's feet and roof (#arch).
        int sides = tunnel ? (lod < LODS - 1 ? 12 : 6) + 2 : lod < LODS - 1 ? 14 : 8;
        float rib = tunnel ? .7f : RIB;
        float[][] centres = new float[stations][], along = new float[stations][], across = new float[stations][];
        float[][] ups = new float[stations][];
        float[] radii = new float[stations], rises = new float[stations];
        float climb = (to[4] - from[4]) / total;
        for (int station = 0; station < stations; station++) {
            float fraction = (float) station / (stations - 1), distance = total * fraction, t = fraction;
            if (!loft) {
                for (int sample = 1; sample <= samples; sample++) {
                    if (lengths[sample] >= distance) {
                        float share = (distance - lengths[sample - 1]) / Math.max(1e-6f, lengths[sample] - lengths[sample - 1]);
                        t = (sample - 1 + share) / samples;
                        break;
                    }
                }
            }
            float[] at = loft ? new float[] { from[0] + (to[0] - from[0]) * t, from[1] + (to[1] - from[1]) * t }
                  : point(curve, t);
            float[] slope = loft ? new float[] { from[2] * (1 - t) + to[2] * endSign * t,
                  from[3] * (1 - t) + to[3] * endSign * t } : tangent(curve, t);
            float flat = (float) Math.hypot(slope[0], slope[1]), tx = slope[0] / flat, ty = slope[1] / flat;
            float floor = from[4] + (to[4] - from[4]) * distance / total, length = (float) Math.sqrt(1 + climb * climb);
            centres[station] = new float[] { at[0], at[1], floor + (tunnel ? SPRING : radius + .4f) };
            // A tunnel's roof over its springing: up to the height its ends ask for, between them in turn.
            rises[station] = tunnel ? Math.max(2, from[5] + (to[5] - from[5]) * distance / total - floor - SPRING) : 0;
            along[station] = new float[] { tx / length, ty / length, climb / length };
            // Linear interpolation of the opening's axes keeps the loft's side paths straight. Do not normalise
            // it: doing so bows the inner wall back into a fold at a tight bend.
            across[station] = loft ? new float[] { slope[1], -slope[0], 0 } : new float[] { ty, -tx, 0 };
            // Up, square to the tube: across x along.
            float[] a = along[station];
            ups[station] = new float[] { -tx * a[2], -ty * a[2], ty * a[1] + tx * a[0] };
            // Collars at the ends, ribs between.
            radii[station] = station <= 1 || station >= stations - 2 ? radius + 1.1f : station % 2 == 0 ? radius
                  : radius + rib;
        }
        // Derive the texture distances and normals from the drawn surface, including its changing roof height,
        // collars and bends. Equal texture density in both directions keeps the corrugations from smearing panels.
        float[][][] profiles = new float[stations][sides + 1][];
        float[][] us = new float[stations][sides + 1], vs = new float[stations][sides + 1];
        for (int station = 0; station < stations; station++) {
            for (int side = 0; side <= sides; side++) {
                float[] p = tunnel ? arch(centres[station], across[station], radii[station],
                      rises[station] + radii[station] - radius, side, sides)
                      : ring(centres[station], across[station], ups[station], radii[station], side, sides);
                profiles[station][side] = p;
                if (station > 0) {
                    float[] q = profiles[station - 1][side];
                    us[station][side] = us[station - 1][side] + Vector3.dst(p[0], p[1], p[2], q[0], q[1], q[2]) / 12;
                }
                if (side > 0) {
                    float[] q = profiles[station][side - 1];
                    vs[station][side] = vs[station][side - 1] + Vector3.dst(p[0], p[1], p[2], q[0], q[1], q[2]) / 12;
                }
            }
        }
        for (int band = 0; band < stations - 1; band++) {
            String material = band == 0 || band == stations - 2 ? PIER : FRAME;
            for (int side = 0; side < sides; side++) {
                float[] a = bellowsVertex(profiles, us, vs, band, band, side, tunnel);
                float[] b = bellowsVertex(profiles, us, vs, band, band, side + 1, tunnel);
                float[] c = bellowsVertex(profiles, us, vs, band, band + 1, side + 1, tunnel);
                float[] d = bellowsVertex(profiles, us, vs, band, band + 1, side, tunnel);
                outward(mesh, material, hex, a, b, c);
                outward(mesh, material, hex, a, c, d);
            }
        }
        // Saddles every few metres, clear of the collars; a tunnel stands on its walls.
        for (int station = 3; station < stations - 3 && !tunnel; station += 3) {
            float[] centre = centres[station], x = across[station];
            float bottom = centre[2] - radius;
            if (bottom > .3f) {
                // Square to the tube on the ground: across turned back a quarter.
                clippedBlock(mesh, hex, PIER, centre[0], centre[1], -x[1], x[0], .5f, radius * .8f, 0, bottom + .4f);
            }
        }
    }

    /**
     * A tunnel's cross-section: left foot on the ground, the half ellipse over its springing, and right foot.
     */
    private static float[] arch(float[] centre, float[] across, float radius, float rise, int point, int points) {
        float out, z;
        if (point == 0 || point == points) {
            out = point == 0 ? -1 : 1;
            z = 0;
        } else {
            double angle = Math.PI * (points - 1 - point) / (points - 2);
            out = (float) Math.cos(angle);
            z = centre[2] + (float) Math.sin(angle) * rise;
        }
        return new float[] { centre[0] + across[0] * out * radius, centre[1] + across[1] * out * radius, z };
    }

    /** A tube's round cross-section in its local frame. */
    private static float[] ring(float[] centre, float[] across, float[] up, float radius, int side, int sides) {
        double angle = 2 * Math.PI * side / sides;
        float c = (float) Math.cos(angle), s = (float) Math.sin(angle);
        return new float[] { centre[0] + (across[0] * c + up[0] * s) * radius,
              centre[1] + (across[1] * c + up[1] * s) * radius, centre[2] + up[2] * s * radius };
    }

    /** Smooth around an arch, sharp at its corrugations: the normal uses the two actual neighbouring profiles. */
    private static float[] bellowsVertex(float[][][] profiles, float[][] us, float[][] vs, int band, int station,
          int point, boolean tunnel) {
        int sides = profiles[station].length - 1;
        int before = point == 0 ? (tunnel ? 0 : sides - 1) : point - 1;
        int after = point == sides ? (tunnel ? sides : 1) : point + 1;
        var across = new Vector3(profiles[station][after]).sub(new Vector3(profiles[station][before]));
        var along = new Vector3(profiles[band + 1][point]).sub(new Vector3(profiles[band][point]));
        var normal = across.crs(along).nor().scl(tunnel ? 1 : -1);
        float[] p = profiles[station][point];
        return vertex(p[0], p[1], p[2], normal.x, normal.y, normal.z, contact(p[2]), us[station][point], vs[station][point]);
    }

    /** A triangle of a tube's wall, wound to face along its vertices' normals. */
    private static void outward(GeneratedMesh mesh, String material, List<float[]> hex, float[] a, float[] b, float[] c) {
        float ex = b[0] - a[0], ey = b[1] - a[1], ez = b[2] - a[2], fx = c[0] - a[0], fy = c[1] - a[1], fz = c[2] - a[2];
        float nx = ey * fz - ez * fy, ny = ez * fx - ex * fz, nz = ex * fy - ey * fx;
        if (nx * (a[3] + b[3] + c[3]) + ny * (a[4] + b[4] + c[4]) + nz * (a[5] + b[5] + c[5]) < 0) {
            mesh.clipped(material, hex, a, c, b);
        } else {
            mesh.clipped(material, hex, a, b, c);
        }
    }

    /** The cubic curve through {@code curve}'s four points at {@code t}. */
    private static float[] point(float[][] curve, float t) {
        float s = 1 - t, a = s * s * s, b = 3 * s * s * t, c = 3 * s * t * t, d = t * t * t;
        return new float[] { a * curve[0][0] + b * curve[1][0] + c * curve[2][0] + d * curve[3][0],
              a * curve[0][1] + b * curve[1][1] + c * curve[2][1] + d * curve[3][1] };
    }

    /** The cubic curve's direction at {@code t}. */
    private static float[] tangent(float[][] curve, float t) {
        float s = 1 - t, a = 3 * s * s, b = 6 * s * t, c = 3 * t * t;
        float x = a * (curve[1][0] - curve[0][0]) + b * (curve[2][0] - curve[1][0]) + c * (curve[3][0] - curve[2][0]);
        float y = a * (curve[1][1] - curve[0][1]) + b * (curve[2][1] - curve[1][1]) + c * (curve[3][1] - curve[2][1]);
        // A curve folded on itself at an end: its chord's way.
        return Math.hypot(x, y) > 1e-5 ? new float[] { x, y }
              : new float[] { curve[3][0] - curve[0][0], curve[3][1] - curve[0][1] };
    }

    /** A convex, counter-clockwise outline grown by {@code by} on every edge (corners stay sharp). */
    private static List<float[]> grown(List<float[]> outline, float by) {
        return outline.isEmpty() ? outline : parapets(outline, -by);
    }

    // ---- The shell -----------------------------------------------------------------------------------------------------

    /** The hex outline about its centre, counter-clockwise from the east corner (BoardGeometry#modelCorner). */
    private static List<float[]> hex() {
        List<float[]> result = new ArrayList<>(6);
        for (int corner = 0; corner < 6; corner++) {
            result.add(new float[] { HexTile.cornerOffsetX(corner, WIDTH), HexTile.cornerOffsetY(corner, HEIGHT) });
        }
        return result;
    }

    /** The outward normal and offset of the hexside towards {@code direction}: n.p = offset along it. */
    private static float[] side(int direction) {
        int edge = Math.floorMod(1 - direction, 6);
        float ax = HexTile.cornerOffsetX(edge, WIDTH), ay = HexTile.cornerOffsetY(edge, HEIGHT);
        float bx = HexTile.cornerOffsetX((edge + 1) % 6, WIDTH), by = HexTile.cornerOffsetY((edge + 1) % 6, HEIGHT);
        float length = (float) Math.hypot(bx - ax, by - ay);
        float nx = (by - ay) / length, ny = -(bx - ax) / length;
        return new float[] { nx, ny, nx * ax + ny * ay, ax, ay };
    }

    /** The hex with the hexsides of {@code closed} (direction bits) moved in by {@code inset}. */
    private static List<float[]> outline(int closed, float inset) {
        List<float[]> result = hex();
        for (int direction = 0; direction < 6; direction++) {
            if ((closed & 1 << direction) == 0) { continue; }
            float[] side = side(direction);
            result = clip(result, side[0], side[1], side[2] - inset, false);
        }
        return result;
    }

    /**
     * The domes' plinth in bands between the heights where a connection ends: in each, the facades of the hexsides closed
     * there stand on the outline's set-back edges; where the next band closes more hexsides a ledge covers the difference;
     * the top band carries the deck.
     */
    private static void shell(GeneratedMesh mesh, float top, float[] reach) {
        TreeSet<Float> breaks = new TreeSet<>(List.of(0f, top));
        for (float connected : reach) { if (connected > EPSILON && connected < top - EPSILON) { breaks.add(connected); } }
        List<Float> heights = List.copyOf(breaks);
        for (int band = 0; band < heights.size() - 1; band++) {
            float bottom = heights.get(band), ceiling = heights.get(band + 1);
            int closed = closed(reach, bottom);
            List<float[]> outline = outline(closed, SETBACK);
            walls(mesh, PLINTH_MATERIAL, outline, closed, SETBACK, bottom, ceiling);
            if (band == heights.size() - 2) {
                flat(mesh, PLINTH_MATERIAL, outline, ceiling, 1);
                continue;
            }
            int next = closed(reach, ceiling);
            List<float[]> remaining = outline;
            for (int direction = 0; direction < 6; direction++) {
                if ((next & ~closed & 1 << direction) == 0) { continue; }
                float[] side = side(direction);
                flat(mesh, PLINTH_MATERIAL, clip(remaining, side[0], side[1], side[2] - SETBACK, true), ceiling, .9f);
                remaining = clip(remaining, side[0], side[1], side[2] - SETBACK, false);
            }
        }
    }

    private static int closed(float[] reach, float height) {
        int result = 0;
        for (int direction = 0; direction < 6; direction++) {
            if (reach[direction] <= height + EPSILON) { result |= 1 << direction; }
        }
        return result;
    }

    /** The facades on the edges of {@code outline} that lie on a closed hexside's line moved in by {@code inset}. */
    private static void walls(GeneratedMesh mesh, String material, List<float[]> outline, int closed, float inset, float bottom,
          float ceiling) {
        for (int i = 0; i < outline.size(); i++) {
            float[] a = outline.get(i), b = outline.get((i + 1) % outline.size());
            float[] side = facadeSide(a, b, closed, inset);
            if (side != null) { facade(mesh, material, a, b, side, bottom, ceiling); }
        }
    }

    /** The closed hexside ({@link #side}) whose line moved in by {@code inset} the edge a to b lies on; null for none. */
    private static float[] facadeSide(float[] a, float[] b, int closed, float inset) {
        for (int direction = 0; direction < 6; direction++) {
            if ((closed & 1 << direction) == 0) { continue; }
            float[] side = side(direction);
            float offset = side[2] - inset;
            if (Math.abs(side[0] * a[0] + side[1] * a[1] - offset) <= EPSILON
                  && Math.abs(side[0] * b[0] + side[1] * b[1] - offset) <= EPSILON) { return side; }
        }
        return null;
    }

    /** A corner pier's half width, how far a pier stands out, its chamfer; its footing's. */
    private static final float CORNER_PIER = 3.3f, PIER_DEPTH = 2.8f, PIER_CHAMFER = .85f, FOOTING_GROW = .9f,
          FOOTING_DEPTH = 3.2f, FOOTING = .5f;

    private record RingPier(float x, float y, float nx, float ny, float bottom, float top, boolean footing) { }

    private static List<RingPier> ringPiers(Dome dome) {
        List<RingPier> result = new ArrayList<>();
        float top = dome.foot() + dome.height();
        for (int pier = 0; pier < 12; pier++) {
            double angle = BAY * (pier + .5);
            float nx = (float) Math.cos(angle), ny = (float) Math.sin(angle), foot = dome.pierFeet().get(pier);
            if (foot < top - 1) {
                result.add(new RingPier(dome.x() + dome.podium() * nx, dome.y() + dome.podium() * ny, nx, ny,
                      foot, top, foot <= dome.foot() + EPSILON));
            }
        }
        return result;
    }

    private static List<float[]> pierProfile(float x, float y, float nx, float ny, float half) {
        float tx = -ny, ty = nx, back = -(.6f * half + .3f);
        float[][] profile = { { half, back }, { half, PIER_DEPTH - PIER_CHAMFER }, { half - PIER_CHAMFER, PIER_DEPTH },
              { -half + PIER_CHAMFER, PIER_DEPTH }, { -half, PIER_DEPTH - PIER_CHAMFER }, { -half, back } };
        List<float[]> ring = new ArrayList<>(profile.length);
        for (float[] point : profile) { ring.add(new float[] { x + tx * point[0] + nx * point[1], y + ty * point[0] + ny * point[1] }); }
        return ring;
    }

    private static List<Cap> pierCaps(List<float[]> profile, float bottom, float top) {
        return List.of(cap(profile, top - .6f, top + 1.3f, .55f), cap(profile, bottom, bottom + .7f, .55f));
    }

    private static List<Cap> domeCaps(Dome dome) {
        List<Cap> caps = new ArrayList<>();
        for (RingPier pier : ringPiers(dome)) {
            caps.addAll(pierCaps(pierProfile(pier.x(), pier.y(), pier.nx(), pier.ny(), CORNER_PIER), pier.bottom(), pier.top()));
        }
        return caps;
    }

    /** A pier facing (nx, ny) at (x, y) on a facade, its back buried in the wall even at a corner; on a footing. */
    private static List<Cap> pier(GeneratedMesh mesh, List<float[]> hex, float x, float y, float nx, float ny, float half, float bottom, float top,
          boolean footing) {
        float tx = -ny, ty = nx, back = -(.6f * half + .3f);
        var ring = pierProfile(x, y, nx, ny, half);
        // The front face takes the plate's whole width, the chamfers and sides its edge strip.
        for (int i = 0; i < ring.size() - 1; i++) {
            float[] a = ring.get(i), b = ring.get(i + 1);
            float[] normal = outward(a, b, x, y);
            float u = i == 2 ? 1 : .12f;
            face(mesh, hex, PIER, a, b, normal[0], normal[1], bottom, top, 0, u);
        }
        clippedFlat(mesh, hex, PIER, counterClockwise(ring), top);
        var caps = pierCaps(ring, bottom, top);
        for (Cap cap : caps) { postCap(mesh, hex, cap); }
        postDetails(mesh, hex, new float[] { x, y }, tx, ty, 0, bottom, top, PIER_DEPTH, half - PIER_CHAMFER, footing);
        // Only the exposed return beyond the adjoining ring wall receives fittings; the buried back stays plain.
        float visibleBack = -half * (float) Math.tan(BAY / 2) + .05f;
        float visibleFront = PIER_DEPTH - PIER_CHAMFER;
        for (float side : new float[] { -1, 1 }) {
            float[] centre = { x + tx * half * side + nx * (visibleBack + visibleFront) / 2,
                  y + ty * half * side + ny * (visibleBack + visibleFront) / 2 };
            postDetails(mesh, hex, centre, -nx * side, -ny * side, 0, bottom, top, 0,
                  (visibleFront - visibleBack) / 2, footing);
        }
        if (footing) {
            float grown = half + FOOTING_GROW;
            List<float[]> base = new ArrayList<>(4);
            for (float[] point : new float[][] { { grown, back }, { grown, FOOTING_DEPTH }, { -grown, FOOTING_DEPTH }, { -grown, back } }) {
                base.add(new float[] { x + tx * point[0] + nx * point[1], y + ty * point[0] + ny * point[1] });
            }
            prism(mesh, hex, PLINTH_MATERIAL, base, bottom, bottom + FOOTING, 3);
        }
        return caps;
    }

    /**
     * An upright prism over {@code outline} (convex) from {@code bottom} to {@code top}, its roof and the faces of its
     * first {@code faces} edges, cut to the hex unless that is null; facades' texture, one repeat per {@link #WALL_REPEAT}.
     */
    private static void prism(GeneratedMesh mesh, List<float[]> hex, String material, List<float[]> outline, float bottom,
          float top, int faces) {
        float cx = 0, cy = 0;
        for (float[] point : outline) { cx += point[0] / outline.size(); cy += point[1] / outline.size(); }
        float along = 0;
        for (int i = 0; i < faces; i++) {
            float[] a = outline.get(i), b = outline.get((i + 1) % outline.size());
            float[] normal = outward(a, b, cx, cy);
            float next = along + (float) Math.hypot(b[0] - a[0], b[1] - a[1]) / WALL_REPEAT;
            face(mesh, hex, material, a, b, normal[0], normal[1], bottom, top, along, next);
            along = next;
        }
        if (hex == null) { flat(mesh, material, counterClockwise(outline), top, 1); }
        else { clippedFlat(mesh, hex, material, counterClockwise(outline), top); }
    }

    /** The horizontal unit normal of the edge a to b that points away from (x, y). */
    private static float[] outward(float[] a, float[] b, float x, float y) {
        float length = (float) Math.hypot(b[0] - a[0], b[1] - a[1]);
        float nx = (b[1] - a[1]) / length, ny = -(b[0] - a[0]) / length;
        return nx * ((a[0] + b[0]) / 2 - x) + ny * ((a[1] + b[1]) / 2 - y) < 0 ? new float[] { -nx, -ny } : new float[] { nx, ny };
    }

    /** {@code polygon} counter-clockwise. */
    private static List<float[]> counterClockwise(List<float[]> polygon) {
        float area = 0;
        for (int i = 0; i < polygon.size(); i++) {
            float[] a = polygon.get(i), b = polygon.get((i + 1) % polygon.size());
            area += a[0] * b[1] - b[0] * a[1];
        }
        return area >= 0 ? polygon : polygon.reversed();
    }

    /** One facade from a to b (counter-clockwise round the share), along hexside {@code side} and facing out from it. */
    private static void facade(GeneratedMesh mesh, String material, float[] a, float[] b, float[] side, float bottom, float ceiling) {
        // Texture along the hexside from its first corner, so every band of the facade lines up.
        float tx = -side[1], ty = side[0];
        float ua = ((a[0] - side[3]) * tx + (a[1] - side[4]) * ty) / WALL_REPEAT;
        float ub = ((b[0] - side[3]) * tx + (b[1] - side[4]) * ty) / WALL_REPEAT;
        float nx = side[0], ny = side[1];
        // V runs down the image as height rises: each repeat stands upright, its floor band low.
        float[] a0 = vertex(a[0], a[1], bottom, nx, ny, 0, contact(bottom), ua, -bottom / WALL_REPEAT);
        float[] b0 = vertex(b[0], b[1], bottom, nx, ny, 0, contact(bottom), ub, -bottom / WALL_REPEAT);
        float[] b1 = vertex(b[0], b[1], ceiling, nx, ny, 0, contact(ceiling), ub, -ceiling / WALL_REPEAT);
        float[] a1 = vertex(a[0], a[1], ceiling, nx, ny, 0, contact(ceiling), ua, -ceiling / WALL_REPEAT);
        mesh.quad(material, a0, b0, b1, a1);
    }

    /**
     * The narrowest face a level lays, in units: a third of a pixel where the level starts, a hex as wide on screen as the
     * rule's threshold and its hysteresis ({@link TreeLod#prop}); every face at the near level.
     */
    private static float detail(GeneratedMesh mesh) {
        return mesh.lod == 0 ? 0 : WIDTH / (TreeLod.PROPS[mesh.lod - 1] * (1 + TreeLod.HYSTERESIS)) / 3;
    }

    /**
     * A block centred at (x, y), {@code along} and {@code across} half sizes along (rx, ry) and across it. A far level
     * lays only its faces at least {@link #detail} wide both ways, and of a facade's {@code relief} strip only its top and
     * its front, at the first far level a line down to a third of that.
     */
    private static void block(GeneratedMesh mesh, String material, float x, float y, float rx, float ry, float along, float across,
          float bottom, float top, boolean relief) {
        boolean far = mesh.lod > 0;
        float detail = detail(mesh);
        List<float[]> corners = new ArrayList<>(4);
        List<float[]> roof = new ArrayList<>(4);
        for (float[] sign : new float[][] { { -1, -1 }, { 1, -1 }, { 1, 1 }, { -1, 1 } }) {
            float px = x + rx * along * sign[0] - ry * across * sign[1];
            float py = y + ry * along * sign[0] + rx * across * sign[1];
            corners.add(new float[] { px, py });
            // The metal's grain runs in V, along the piece, at the same scale as its sides. These local UVs also
            // survive clippedBlock's hex cuts without restarting at each share's origin.
            roof.add(vertex(px, py, top, 0, 0, 1, 1, (sign[1] + 1) * across / 12, (sign[0] + 1) * along / 12));
        }
        if (!far || 2 * Math.min(along, across) >= detail) { mesh.polygon(material, roof); }
        for (int i = 0; i < 4; i++) {
            // A relief strip's back faces into its wall.
            if (relief && i == 2) { continue; }
            float[] a = corners.get(i), b = corners.get((i + 1) % 4);
            float length = (float) Math.hypot(b[0] - a[0], b[1] - a[1]);
            // The first side faces -across: a relief strip's front, which beside the near level (the first far one) still
            // shows as a line down to a third of the rest's width.
            boolean front = relief && i == 0;
            float narrow = Math.min(length, top - bottom), wide = Math.max(length, top - bottom);
            float line = mesh.lod == 1 ? detail / 3 : detail;
            if (far && (relief && !front || (front ? narrow < line || wide < detail : narrow < detail))) { continue; }
            float nx = (b[1] - a[1]) / length, ny = -(b[0] - a[0]) / length;
            float[] a0 = vertex(a[0], a[1], bottom, nx, ny, 0, .8f, 0, 0), b0 = vertex(b[0], b[1], bottom, nx, ny, 0, .8f, length / 12, 0);
            float[] b1 = vertex(b[0], b[1], top, nx, ny, 0, 1, length / 12, (top - bottom) / 12);
            float[] a1 = vertex(a[0], a[1], top, nx, ny, 0, 1, 0, (top - bottom) / 12);
            mesh.quad(material, a0, b0, b1, a1);
        }
    }

    /** The darkening where a facade meets the ground: dust and contact shadow over its first metres. */
    private static float contact(float z) { return .72f + .28f * Math.min(1, Math.max(0, z / 8)); }

    /**
     * A horizontal polygon at {@code z}, textured along the board's axes, one repeat a column's width across and half a
     * hex up: every hex centre lies on a whole repeat, so roofs and decks continue across hexes without a per-hex offset.
     */
    private static void flat(GeneratedMesh mesh, String material, List<float[]> polygon, float z, float shade) {
        if (polygon.isEmpty()) { return; }
        List<float[]> vertices = new ArrayList<>(polygon.size());
        for (float[] point : polygon) { vertices.add(deck(point[0], point[1], z, shade)); }
        for (int i = 1; i < vertices.size() - 1; i++) { mesh.triangle(material, vertices.get(0), vertices.get(i), vertices.get(i + 1)); }
    }

    /** {@link #flat}, cut to the hex: a part of a dome's building over whichever shares it stands. */
    private static void clippedFlat(GeneratedMesh mesh, List<float[]> hex, String material, List<float[]> polygon, float z) {
        clippedPolygon(mesh, hex, material, polygon.stream().map(point -> deck(point[0], point[1], z, 1)).toList());
    }

    /** Concave corridor bends need triangulation rather than a fan across their empty inside corner. */
    private static void clippedPolygon(GeneratedMesh mesh, List<float[]> hex, String material, List<float[]> vertices) {
        float[] xy = new float[vertices.size() * 2];
        for (int index = 0; index < vertices.size(); index++) {
            xy[index * 2] = vertices.get(index)[0]; xy[index * 2 + 1] = vertices.get(index)[1];
        }
        var indices = Triangulation.polygon(xy);
        for (int index = 0; index < indices.length; index += 3) {
            mesh.clipped(material, hex, vertices.get(indices[index]), vertices.get(indices[index + 2]),
                  vertices.get(indices[index + 1]));
        }
    }

    /** A point of a horizontal surface, textured along the board's axes ({@link #flat}). */
    private static float[] deck(float x, float y, float z, float shade) {
        return vertex(x, y, z, 0, 0, 1, shade, x / (WIDTH * .75f), -y / (HEIGHT / 2));
    }

    // ---- The dome ------------------------------------------------------------------------------------------------------

    /**
     * A geodesic dome: a vertex-up icosphere's upper half (an even frequency puts its equator on a vertex ring),
     * flattened to its rise, glass panels between struts, and a ring beam at its foot; only what lies over this hex is
     * kept.
     */
    private static void dome(GeneratedMesh mesh, List<float[]> hex, Design design, Dome dome, int lod) {
        float radius = dome.radius(), rise = dome.apex() - dome.ring();
        var geodesic = Geodesic.hemisphere(dome.frequency());
        List<Vector3> points = new ArrayList<>(geodesic.points().size());
        for (Vector3 unit : geodesic.points()) {
            points.add(new Vector3(dome.x() + radius * unit.x, dome.y() + radius * unit.y, dome.ring() + rise * unit.z));
        }
        for (int[] face : geodesic.faces()) {
            Vector3 a = points.get(face[0]), b = points.get(face[1]), c = points.get(face[2]);
            // The dome's own normals: a reflection runs across the panels as over one curved shell.
            mesh.clipped(GLASS, hex, panel(a, design, dome), panel(b, design, dome), panel(c, design, dome));
        }
        podium(mesh, hex, dome);
        float gauge = Math.clamp(radius / 45, .6f, 1);
        for (int[] edge : geodesic.edges()) { strut(mesh, hex, dome, points.get(edge[0]), points.get(edge[1]), gauge, lod); }
        ring(mesh, hex, dome, lod);
    }

    private static float[] panel(Vector3 point, Design design, Dome dome) {
        Vector3 normal = dome.normal(point);
        float[] tint = PANES.get(design);
        // Deeper towards the foot, where more glass lies between the eye and the floor: the dome reads as round from above.
        float deep = 1 - (point.z - dome.ring()) / (dome.apex() - dome.ring()), shade = 1 - .45f * deep;
        return new float[] { point.x, point.y, point.z, normal.x, normal.y, normal.z, tint[0] * shade, tint[1] * shade, tint[2] * shade,
              tint[3] + .34f * deep,
              (point.x - dome.x()) / 24, (point.y - dome.y()) / 24 };
    }

    /** The panes' colour and opacity over the glass's own: a colony's blue, a park's clearer green. */
    private static final Map<Design, float[]> PANES = Map.of(Design.DOME, new float[] { .85f, 1.5f, 2.3f, .5f },
          Design.BIODOME, new float[] { .8f, 2.1f, .7f, .3f });

    /**
     * The podium: a ring building between the dome's ring beam and a twelve-sided outline, faced with the annexes'
     * panels inside and out, with fitted deck panels and armored piers at the twelve corners.
     */
    private static void podium(GeneratedMesh mesh, List<float[]> hex, Dome dome) {
        int sides = 12, steps = 4, segments = sides * steps;
        float inner = dome.radius() + 1.4f, corner = dome.podium(), bottom = dome.foot(), top = dome.foot() + dome.height();
        float flat = corner * CORNER;
        float x = dome.x(), y = dome.y();
        List<Cap> caps = new ArrayList<>();
        float perimeter = 0;
        for (int segment = 0; segment < segments; segment++) {
            double bay = BAY * (segment / steps);
            double a = BAY * ((float) segment / steps - .5), b = BAY * ((segment + 1f) / steps - .5);
            // The outline's point at each angle, on its side's straight line.
            float oa = flat / (float) Math.cos(a - bay), ob = flat / (float) Math.cos(b - bay);
            float ca = (float) Math.cos(a), sa = (float) Math.sin(a), cb = (float) Math.cos(b), sb = (float) Math.sin(b);
            float ax = x + oa * ca, ay = y + oa * sa, bx = x + ob * cb, by = y + ob * sb;
            float length = (float) Math.hypot(bx - ax, by - ay);
            float nx = (by - ay) / length, ny = -(bx - ax) / length;
            float u0 = perimeter / WALL_REPEAT, u1 = (perimeter + length) / WALL_REPEAT;
            perimeter += length;
            float v0 = -bottom / WALL_REPEAT, v1 = -top / WALL_REPEAT;
            float[] w0 = vertex(ax, ay, bottom, nx, ny, 0, contact(0), u0, v0), w1 = vertex(bx, by, bottom, nx, ny, 0, contact(0), u1, v0);
            float[] w2 = vertex(bx, by, top, nx, ny, 0, 1, u1, v1), w3 = vertex(ax, ay, top, nx, ny, 0, 1, u0, v1);
            mesh.clipped(WALL, hex, w0, w1, w2);
            mesh.clipped(WALL, hex, w0, w2, w3);
            // Each rib-bounded bay has a straight outer edge. Lay square panels along that edge, rather than
            // warping them by angle/radius. All four segments and all hex shares use the same bay's axes.
            float ux = -(float) Math.sin(bay), uy = (float) Math.cos(bay);
            float[][] corners = { deck(ax, ay, top, 1), deck(bx, by, top, 1),
                  deck(x + inner * cb, y + inner * sb, top, 1), deck(x + inner * ca, y + inner * sa, top, 1) };
            for (float[] v : corners) {
                float dx = v[0] - x, dy = v[1] - y;
                v[10] = (dx * ux + dy * uy + corner * (float) Math.sin(BAY / 2)) / ROOF_REPEAT;
                v[11] = (dx * uy - dy * ux - flat) / ROOF_REPEAT;
            }
            mesh.clipped(ROOF, hex, corners[0], corners[1], corners[2]);
            mesh.clipped(ROOF, hex, corners[0], corners[2], corners[3]);
            // Its inner wall faces the dome, under the glass, down to its floor.
            float vf = -floor(dome) / WALL_REPEAT;
            float[] i0 = vertex(x + inner * cb, y + inner * sb, floor(dome), -cb, -sb, 0, contact(0), u1, vf);
            float[] i1 = vertex(x + inner * ca, y + inner * sa, floor(dome), -ca, -sa, 0, contact(0), u0, vf);
            float[] i2 = vertex(x + inner * ca, y + inner * sa, top, -ca, -sa, 0, 1, u0, v1);
            float[] i3 = vertex(x + inner * cb, y + inner * sb, top, -cb, -sb, 0, 1, u1, v1);
            mesh.clipped(WALL, hex, i0, i1, i2);
            mesh.clipped(WALL, hex, i0, i2, i3);
            // A light band round the floor.
            float lit = inner - .05f, foot = floor(dome) + 1.4f, head = foot + 1;
            float[] l0 = vertex(x + lit * cb, y + lit * sb, foot, -cb, -sb, 0, 1, 1, 0), l1 = vertex(x + lit * ca, y + lit * sa, foot, -ca, -sa, 0, 1, 0, 0);
            float[] l2 = vertex(x + lit * ca, y + lit * sa, head, -ca, -sa, 0, 1, 0, 1), l3 = vertex(x + lit * cb, y + lit * sb, head, -cb, -sb, 0, 1, 1, 1);
            mesh.clipped(LIGHT, hex, l0, l1, l2);
            mesh.clipped(LIGHT, hex, l0, l2, l3);
        }
        for (RingPier pier : ringPiers(dome)) {
            caps.addAll(pier(mesh, hex, pier.x(), pier.y(), pier.nx(), pier.ny(), CORNER_PIER, pier.bottom(), pier.top(), pier.footing()));
        }
        // The ring roof in bays, one a side: steel ribs on the corners' radial lines and a steel rim along the outline.
        float rib = 1.25f;
        for (int k = 0; k < sides; k++) {
            double angle = BAY * (k + .5);
            float ux = (float) Math.cos(angle), uy = (float) Math.sin(angle), reach = (corner - inner) / 2;
            clippedBlock(mesh, hex, PIER, x + ux * (inner + reach), y + uy * (inner + reach), ux, uy, reach, rib, top,
                  top + .95f);
            clippedBlock(mesh, hex, HARDWARE, x + ux * (inner + reach), y + uy * (inner + reach), ux, uy,
                  reach, .85f, top + .92f, top + 1.02f);
            // Its end clamps, a unit long, not from far.
            for (float at : mesh.lod == 0 ? new float[] { inner + 2, corner - 2 } : new float[0]) {
                clippedBlock(mesh, hex, PIER, x + ux * at, y + uy * at, ux, uy, .5f, rib + .22f, top, top + 1.1f);
                fastener(mesh, hex, new Vector3(x + ux * at, y + uy * at, top + 1.12f), Vector3.Z, .18f);
            }
        }
        float half = corner * (float) Math.sin(BAY / 2);
        for (int side = 0; side < sides; side++) {
            double angle = BAY * side;
            float ux = (float) Math.cos(angle), uy = (float) Math.sin(angle);
            float[] a = { x + flat * ux + half * uy, y + flat * uy - half * ux };
            float[] b = { x + flat * ux - half * uy, y + flat * uy + half * ux };
            float scale = 1 - RIM / flat;
            float[] c = { x + (a[0] - x) * scale, y + (a[1] - y) * scale };
            float[] d = { x + (b[0] - x) * scale, y + (b[1] - y) * scale };
            coping(mesh, hex, a, b, c, d, top, 2 * half * side, caps);
            facadeDetails(mesh, hex, a, b, bottom, top, true, true);
            rimPlates(mesh, hex, dome, side, inner + .3f, flat - RIM - .25f, rib + .35f);
        }
    }

    /** How far a wing's plinth stands out from its walls. */
    private static final float APRON = 3;
    /**
     * What a wing's walls carry, swept along them: how far in and how far over its roof each line lies. A tower's
     * overhanging band under a broad armored slope and its rail; a deck's outer wall, armor sloping up in two steps.
     */
    private static final float[][] TOWER_ARMOR = { { 0, -8.5f }, { -1.3f, -7.6f }, { -1.3f, -4.4f }, { 6.2f, 1.1f }, { 7.4f, 1.1f }, { 7.4f, 0 } },
          DECK_ARMOR = { { 0, -14 }, { 3.4f, -5.6f }, { 4.7f, -5.2f }, { 6.8f, .9f }, { 8, .9f }, { 8, 0 } };
    /** The slopes among those bands, laid with armor plates of this shade; the rest is dark trim. */
    private static final Map<Integer, Float> TOWER_PLATES = Map.of(2, .95f), DECK_PLATES = Map.of(0, .7f, 2, .85f);
    /** The turn between a deck's joints round the dome and the length of a slope's plates. */
    private static final double SECTOR = Math.PI / 30;
    private static final float ARMOR_PLATE = 15;

    /**
     * A wing, cut to the hex: its walls on their plinth or on the lower roof beyond them, their armor, its roof in
     * plates, round the dome on a deck and along a tower.
     */
    private static void wing(GeneratedMesh mesh, List<float[]> hex, Dome dome, Wing wing) {
        var outline = wing.about(dome.x(), dome.y());
        float left = Float.POSITIVE_INFINITY, right = Float.NEGATIVE_INFINITY, low = left, high = right;
        for (float[] p : outline) {
            left = Math.min(left, p[0]); right = Math.max(right, p[0]); low = Math.min(low, p[1]); high = Math.max(high, p[1]);
        }
        float reach = WIDTH + APRON + 1;
        if (left > reach || right < -reach || low > reach || high < -reach) { return; }
        boolean deck = wing.facing() == null;
        float foot = dome.foot(), top = foot + wing.top();
        float[][] armor = deck ? DECK_ARMOR : TOWER_ARMOR;
        List<List<float[]>> lines = new ArrayList<>();
        for (float[] line : armor) { lines.add(offset(wing, outline, line[0])); }
        var apron = offset(wing, outline, -APRON); var kerb = offset(wing, outline, -APRON * .8f);
        for (int edge = 0; edge < outline.size(); edge++) {
            if (!wing.wall(edge)) { continue; }
            int next = (edge + 1) % outline.size();
            float[] a = outline.get(edge), b = outline.get(next);
            float length = (float) Math.hypot(b[0] - a[0], b[1] - a[1]), nx = (b[1] - a[1]) / length, ny = (a[0] - b[0]) / length;
            float bottom = foot + wing.feet().get(edge), head = Math.max(bottom, top + armor[0][1]);
            if (wing.feet().get(edge) <= EPSILON && foot > EPSILON) {
                slope(mesh, hex, PLINTH_MATERIAL, apron, kerb, edge, nx, ny, 0, foot * .6f, .9f);
                slope(mesh, hex, PLINTH_MATERIAL, kerb, outline, edge, nx, ny, foot * .6f, foot, 1);
            }
            boolean cut = length < 14;
            if (head > bottom + EPSILON) {
                face(mesh, hex, cut ? PIER : WALL, a, b, nx, ny, bottom, head, 0, length / WALL_REPEAT);
                if (!cut) {
                    facadeDetails(mesh, hex, a, b, bottom, head, true, true);
                    // It has no posts: a flat pier at either end closes its bays.
                    for (float at : new float[] { 0, length - WALL_POST }) {
                        facadeStrip(mesh, hex, PIER, a, -ny, nx, at, at + WALL_POST, .6f, 1.2f, bottom, head);
                    }
                }
                else if (length > 5) {
                    postDetails(mesh, hex, new float[] { (a[0] + b[0]) / 2, (a[1] + b[1]) / 2 }, -ny, nx, 0, bottom, head, 0,
                          length / 2 - .8f, true);
                }
            }
            for (int band = 0; band < armor.length - 1; band++) {
                float shade = (deck ? DECK_PLATES : TOWER_PLATES).getOrDefault(band, 0f);
                float z0 = Math.max(bottom, top + armor[band][1]), z1 = Math.max(bottom, top + armor[band + 1][1]);
                var from = lines.get(band); var to = lines.get(band + 1);
                boolean plated = shade > 0 && mesh.lod < LODS - 1;
                slope(mesh, hex, PIER, from, to, edge, nx, ny, z0, z1, shade > 0 && !plated ? shade : .5f);
                if (plated) { armorPlates(mesh, hex, a, b, from, to, edge, nx, ny, z0, z1, shade); }
            }
        }
        var roof = lines.getLast();
        clippedPolygon(mesh, hex, ROOF, roof.stream().map(p -> deck(p[0], p[1], top, 1)).toList());
        for (int edge = 0; edge < outline.size(); edge++) {
            // A kerb where it joins what stands above it.
            float[] a = roof.get(edge), b = roof.get((edge + 1) % outline.size());
            float length = (float) Math.hypot(b[0] - a[0], b[1] - a[1]);
            if (wing.wall(edge) || length < 4) { continue; }
            float tx = (b[0] - a[0]) / length, ty = (b[1] - a[1]) / length;
            clippedBlock(mesh, hex, PIER, (a[0] + b[0]) / 2 - ty * .5f, (a[1] + b[1]) / 2 + tx * .5f, tx, ty, length / 2, .5f, top, top + .8f);
        }
        if (deck) { deckRoof(mesh, hex, dome, wing, outline, roof, top); }
        else {
            // Laid from the middle of its front, so that its joints run along the way it faces.
            Point middle = wing.middles().getFirst();
            roofPlates(mesh, hex, roof, new Point(-dome.x() - middle.x(), -dome.y() - middle.y()), wing.facing(), top);
        }
    }

    /**
     * A wing's outline with its walls moved in by {@code by}, out where negative; an edge without a wall keeps its line,
     * so that the walls beside it end against what stands there. A short edge that would turn over closes to a point.
     */
    private static List<float[]> offset(Wing wing, List<float[]> outline, float by) {
        int size = outline.size();
        List<float[]> lines = new ArrayList<>(size), result = new ArrayList<>(size);
        for (int edge = 0; edge < size; edge++) {
            lines.add(shifted(outline.get(edge), outline.get((edge + 1) % size), wing.wall(edge) ? by : 0));
        }
        for (int corner = 0; corner < size; corner++) {
            float[] before = lines.get((corner + size - 1) % size), after = lines.get(corner), at = outline.get(corner);
            float turn = Math.abs(before[2] * after[3] - before[3] * after[2]) / (float) (Math.hypot(before[2], before[3]) * Math.hypot(after[2], after[3]));
            float[] point = turn > .12f ? meet(before, after) : offsetMeet(before, before, at);
            result.add(point);
        }
        for (int edge = 0; edge < size; edge++) {
            int next = (edge + 1) % size;
            float[] a = outline.get(edge), b = outline.get(next), c = result.get(edge), d = result.get(next);
            if ((b[0] - a[0]) * (d[0] - c[0]) + (b[1] - a[1]) * (d[1] - c[1]) < 0) {
                float[] point = { (c[0] + d[0]) / 2, (c[1] + d[1]) / 2 };
                result.set(edge, point); result.set(next, point);
            }
        }
        return result;
    }

    /** One edge's band between two lines ({@link #offset}) at two heights. */
    private static void slope(GeneratedMesh mesh, List<float[]> hex, String material, List<float[]> from, List<float[]> to, int edge,
          float nx, float ny, float z0, float z1, float shade) {
        int next = (edge + 1) % from.size();
        slope(mesh, hex, material, new float[][] { from.get(edge), from.get(next), to.get(next), to.get(edge) }, nx, ny, z0, z1, shade);
    }

    /** A sloping quad over a wall facing (nx, ny): its low side at {@code z0}, its high side, wound on, at {@code z1}. */
    private static void slope(GeneratedMesh mesh, List<float[]> hex, String material, float[][] quad, float nx, float ny, float z0, float z1,
          float shade) {
        float in = (quad[0][0] - quad[3][0]) * nx + (quad[0][1] - quad[3][1]) * ny, up = z1 - z0, run = (float) Math.hypot(in, up);
        if (run < EPSILON) { return; }
        float repeat = material.equals(PIER) ? 12 : ROOF_REPEAT;
        float[][] corners = new float[4][];
        for (int corner = 0; corner < 4; corner++) {
            float[] p = quad[corner];
            boolean high = corner > 1;
            corners[corner] = vertex(p[0], p[1], high ? z1 : z0, nx * up / run, ny * up / run, in / run, shade,
                  (p[1] * nx - p[0] * ny) / repeat, high ? run / repeat : 0);
        }
        outward(mesh, material, hex, corners[0], corners[1], corners[2]);
        outward(mesh, material, hex, corners[0], corners[2], corners[3]);
    }

    /** A slope's armor in plates about as long as {@link #ARMOR_PLATE}, a joint between them and a dark edge around. */
    private static void armorPlates(GeneratedMesh mesh, List<float[]> hex, float[] a, float[] b, List<float[]> from, List<float[]> to,
          int edge, float nx, float ny, float z0, float z1, float shade) {
        float length = (float) Math.hypot(b[0] - a[0], b[1] - a[1]), tx = -ny, ty = nx;
        int next = (edge + 1) % from.size(), count = Math.max(1, Math.round(length / ARMOR_PLATE));
        float[][] ends = { from.get(edge), from.get(next), to.get(next), to.get(edge) };
        float[] along = new float[4], in = new float[4];
        for (int corner = 0; corner < 4; corner++) {
            along[corner] = (ends[corner][0] - a[0]) * tx + (ends[corner][1] - a[1]) * ty;
            in[corner] = (a[0] - ends[corner][0]) * nx + (a[1] - ends[corner][1]) * ny;
        }
        float run = (float) Math.hypot(in[3] - in[0], z1 - z0), margin = .3f / run;
        float lift = .1f, ox = nx * (z1 - z0) / run * lift, oy = ny * (z1 - z0) / run * lift, oz = (in[3] - in[0]) / run * lift;
        for (int plate = 0; plate < count; plate++) {
            float start = length * plate / count + JOINT, end = length * (plate + 1) / count - JOINT;
            float[] at = { plate == 0 ? along[0] + JOINT : start, plate == count - 1 ? along[1] - JOINT : end,
                  plate == count - 1 ? along[2] - JOINT : end, plate == 0 ? along[3] + JOINT : start };
            if (at[1] <= at[0] || at[2] <= at[3]) { continue; }
            float[][] quad = new float[4][];
            for (int corner = 0; corner < 4; corner++) {
                float share = corner > 1 ? 1 - margin : margin, depth = in[0] + (in[3] - in[0]) * share;
                float s = at[corner == 0 || corner == 3 ? 0 : 1] + (at[corner == 0 || corner == 3 ? 3 : 2] - at[corner == 0 || corner == 3 ? 0 : 1]) * share;
                quad[corner] = new float[] { a[0] + tx * s - nx * depth + ox, a[1] + ty * s - ny * depth + oy };
            }
            float rise = (z1 - z0) * margin;
            var random = new SplittableRandom(Math.round(length * 100) * 31L + edge * 1_009L + plate * 9_973L);
            slope(mesh, hex, PIER, quad, nx, ny, z0 + rise + oz, z1 - rise + oz, shade * (.88f + .24f * random.nextFloat()));
        }
    }

    /** Where a ray from the dome's centre crosses an outline about it: the distances, inward and outward crossings in turn. */
    private static List<float[]> crossings(List<float[]> outline, float x, float y, float ux, float uy) {
        List<float[]> result = new ArrayList<>();
        for (int edge = 0; edge < outline.size(); edge++) {
            float[] a = outline.get(edge), b = outline.get((edge + 1) % outline.size());
            float before = (a[0] - x) * uy - (a[1] - y) * ux, after = (b[0] - x) * uy - (b[1] - y) * ux;
            if (before > 0 == after > 0) { continue; }
            float share = before / (before - after), px = a[0] + (b[0] - a[0]) * share - x, py = a[1] + (b[1] - a[1]) * share - y;
            float from = px * ux + py * uy;
            if (from > 0) { result.add(new float[] { from, edge }); }
        }
        result.sort(Comparator.comparingDouble(crossing -> crossing[0]));
        return result;
    }

    /**
     * A deck's roof in plates between joints that point to the dome's centre, a steel rail on every other joint and a
     * rib down the outer wall below it.
     */
    private static void deckRoof(GeneratedMesh mesh, List<float[]> hex, Dome dome, Wing wing, List<float[]> outline, List<float[]> roof, float top) {
        if (mesh.lod == LODS - 1) { return; }
        float x = dome.x(), y = dome.y(), inner = dome.podium() * .9f, outer = inner;
        for (float[] p : roof) { outer = Math.max(outer, (float) Math.hypot(p[0] - x, p[1] - y) * 1.02f); }
        Area whole = area(roof), here = area(hex);
        for (int sector = 0; sector < Math.round(2 * Math.PI / SECTOR); sector++) {
            float ux = (float) Math.cos(sector * SECTOR), uy = (float) Math.sin(sector * SECTOR);
            float vx = (float) Math.cos((sector + 1) * SECTOR), vy = (float) Math.sin((sector + 1) * SECTOR);
            if (sector % 2 == 0) { rail(mesh, hex, wing, outline, roof, x, y, ux, uy, dome.foot(), top); }
            var random = new SplittableRandom(dome.seed() * 31 + sector);
            float from = inner;
            for (float to = dome.podium() + 6 + 16 * random.nextFloat(); from < outer; from = to, to += 15 + 14 * random.nextFloat()) {
                float shade = .94f + .34f * random.nextFloat();
                List<float[]> cell = List.of(new float[] { x + ux * from, y + uy * from }, new float[] { x + ux * to, y + uy * to },
                      new float[] { x + vx * to, y + vy * to }, new float[] { x + vx * from, y + vy * from });
                Area plate = area(parapets(cell, JOINT * 1.3f));
                if (!here.intersects(plate.getBounds2D())) { continue; }
                plate.intersect(whole);
                for (var loop : outlines(plate)) { plate(mesh, hex, counterClockwise(loop), top, shade); }
            }
        }
    }

    private static void rail(GeneratedMesh mesh, List<float[]> hex, Wing wing, List<float[]> outline, List<float[]> roof, float x, float y,
          float ux, float uy, float foot, float top) {
        var across = crossings(roof, x, y, ux, uy);
        for (int at = 0; at + 1 < across.size(); at += 2) {
            float from = across.get(at)[0], to = across.get(at + 1)[0], half = (to - from) / 2;
            if (half < 4) { continue; }
            clippedBlock(mesh, hex, PIER, x + ux * (from + half), y + uy * (from + half), ux, uy, half, .75f, top, top + .85f);
            clippedBlock(mesh, hex, HARDWARE, x + ux * (from + half), y + uy * (from + half), ux, uy, half, .3f, top + .85f, top + 1.05f);
        }
        for (float[] crossing : crossings(outline, x, y, ux, uy)) {
            int edge = (int) crossing[1];
            if (!wing.wall(edge)) { continue; }
            float[] a = outline.get(edge), b = outline.get((edge + 1) % outline.size());
            float length = (float) Math.hypot(b[0] - a[0], b[1] - a[1]), tx = (b[0] - a[0]) / length, ty = (b[1] - a[1]) / length;
            float px = x + ux * crossing[0], py = y + uy * crossing[0], along = (px - a[0]) * tx + (py - a[1]) * ty;
            if (along < 5 || along > length - 5) { continue; }
            rib(mesh, hex, px, py, ty, -tx, Math.max(foot + wing.feet().get(edge), top + DECK_ARMOR[0][1]), top);
        }
    }

    /** A rib proud of a deck's armor, down the wall that faces (nx, ny) at (x, y). */
    private static void rib(GeneratedMesh mesh, List<float[]> hex, float x, float y, float nx, float ny, float bottom, float top) {
        float half = 1.1f, tx = -ny, ty = nx, proud = 1.1f;
        for (int band = 0; band < 4; band++) {
            float in0 = DECK_ARMOR[band][0], in1 = DECK_ARMOR[band + 1][0];
            float z0 = Math.max(bottom, top + DECK_ARMOR[band][1] + (band == 0 ? 0 : .5f)), z1 = top + DECK_ARMOR[band + 1][1] + .5f;
            float[][] quad = new float[4][];
            for (int corner = 0; corner < 4; corner++) {
                float in = (corner > 1 ? in1 : in0) - proud, side = corner == 0 || corner == 3 ? -half : half;
                quad[corner] = new float[] { x - nx * in + tx * side, y - ny * in + ty * side };
            }
            slope(mesh, hex, PIER, quad, nx, ny, z0, z1, 1);
            for (int side = -1; side <= 1; side += 2) {
                float sx = x + tx * half * side, sy = y + ty * half * side;
                float[][] cheek = { { sx - nx * (in0 - proud), sy - ny * (in0 - proud), z0 }, { sx - nx * in0, sy - ny * in0, z0 - .6f },
                      { sx - nx * in1, sy - ny * in1, z1 - .6f }, { sx - nx * (in1 - proud), sy - ny * (in1 - proud), z1 } };
                float[][] corners = new float[4][];
                for (int k = 0; k < 4; k++) {
                    corners[k] = vertex(cheek[k][0], cheek[k][1], cheek[k][2], tx * side, ty * side, 0, .85f, cheek[k][2] / 12, k / 12f);
                }
                outward(mesh, PIER, hex, corners[0], corners[1], corners[2]);
                outward(mesh, PIER, hex, corners[0], corners[2], corners[3]);
            }
        }
    }

    /** How wide the podium's coping lies along its outline. */
    private static final float RIM = 2.6f;
    /** A roof panel's side, two to the deck texture's repeat; how high its armor plates stand and the joint round them. */
    private static final float PANEL = ROOF_REPEAT / 2, PLATE_RISE = .3f, JOINT = .16f;

    /** Fitted armor over one bay of the ring's roof, its joints on radial lines; some plates are cut across. */
    private static void rimPlates(GeneratedMesh mesh, List<float[]> hex, Dome dome, int bay, float inner, float outer, float rib) {
        if (mesh.lod == LODS - 1 || outer - inner < 2) { return; }
        var random = new SplittableRandom(dome.seed() + bay);
        double angle = BAY * bay, slant = Math.tan(BAY / 2);
        float ux = (float) Math.cos(angle), uy = (float) Math.sin(angle);
        int count = Math.max(1, Math.round(2 * outer * (float) slant / 17));
        for (int plate = 0; plate < count; plate++) {
            float low = 2f * plate / count - 1, high = 2f * (plate + 1) / count - 1;
            float cut = outer - inner > 6 && random.nextInt(3) == 0 ? .3f + .4f * random.nextFloat() : 1;
            for (int part = 0; part < (cut < 1 ? 2 : 1); part++) {
                List<float[]> outline = new ArrayList<>(4);
                for (int corner = 0; corner < 4; corner++) {
                    boolean out = corner == 0 || corner == 1;
                    float across = corner == 0 || corner == 3 ? low : high, joint = corner == 0 || corner == 3 ? JOINT : -JOINT;
                    // The inner edge follows the ring beam's circle; a cut runs straight between.
                    float edge = (float) Math.sqrt(inner * inner - Math.pow(across * inner * Math.sin(BAY / 2), 2)) + .2f;
                    float share = out ? part == 0 ? 1 : cut : cut < 1 && part == 0 ? cut : 0;
                    float at = edge + (outer - edge) * share + (share == cut && cut < 1 ? part == 0 ? JOINT : -JOINT : 0);
                    float along = across * (at * (float) slant - rib) + joint;
                    outline.add(new float[] { dome.x() + ux * at - uy * along, dome.y() + uy * at + ux * along });
                }
                plate(mesh, hex, counterClockwise(outline), dome.ring(), .8f + .34f * random.nextFloat());
            }
        }
    }

    /** Armor plates over a flat roof, on its panels' grid: whole texture repeats, most cut into halves or quarters. */
    private static void roofPlates(GeneratedMesh mesh, List<float[]> hex, List<float[]> roof, Point origin, Point axis, float top) {
        if (mesh.lod == LODS - 1) { return; }
        Area whole = area(roof);
        for (int[] cell : cells(roof, origin, axis, ROOF_REPEAT)) {
            var random = cellRandom(cell);
            int cut = random.nextInt(5), columns = cut < 3 ? 2 : 1, rows = cut > 1 && cut < 4 ? 2 : 1;
            for (int part = 0; part < columns * rows; part++) {
                float wide = ROOF_REPEAT / columns, deep = ROOF_REPEAT / rows;
                float u = cell[0] * ROOF_REPEAT + part % columns * wide, v = cell[1] * ROOF_REPEAT + part / columns * deep;
                List<float[]> outline = new ArrayList<>(4);
                for (float[] corner : new float[][] { { JOINT, JOINT }, { wide - JOINT, JOINT }, { wide - JOINT, deep - JOINT }, { JOINT, deep - JOINT } }) {
                    float along = u + corner[0], across = v + corner[1];
                    outline.add(new float[] { along * axis.x() + across * axis.y() - origin.x(), along * axis.y() - across * axis.x() - origin.y() });
                }
                Area plate = area(outline);
                plate.intersect(whole);
                float shade = .8f + .34f * random.nextFloat();
                for (var loop : outlines(plate)) { plate(mesh, hex, counterClockwise(loop), top, shade); }
            }
        }
    }

    /** One armor plate on a roof at {@code top}: bevelled where near, else its face alone. */
    private static void plate(GeneratedMesh mesh, List<float[]> hex, List<float[]> outline, float top, float shade) {
        var face = outline;
        if (mesh.lod == 0) {
            var inset = parapets(outline, PLATE_RISE * .8f);
            boolean whole = true;
            for (int i = 0; i < outline.size(); i++) {
                float[] a = outline.get(i), b = outline.get((i + 1) % outline.size()), c = inset.get(i), d = inset.get((i + 1) % outline.size());
                whole &= (b[0] - a[0]) * (d[0] - c[0]) + (b[1] - a[1]) * (d[1] - c[1]) > 0
                      && Math.hypot(c[0] - a[0], c[1] - a[1]) < 3 * PLATE_RISE;
            }
            if (whole) { face = inset; }
            for (int i = 0; i < outline.size(); i++) {
                float[] a = outline.get(i), b = outline.get((i + 1) % outline.size()), c = face.get((i + 1) % outline.size()), d = face.get(i);
                float length = (float) Math.hypot(b[0] - a[0], b[1] - a[1]), lean = whole ? .7071f : 1, up = whole ? .7071f : 0;
                float nx = (b[1] - a[1]) / length * lean, ny = -(b[0] - a[0]) / length * lean;
                float[][] corners = { deck(a[0], a[1], top, shade), deck(b[0], b[1], top, shade),
                      deck(c[0], c[1], top + PLATE_RISE, shade), deck(d[0], d[1], top + PLATE_RISE, shade) };
                for (float[] corner : corners) { corner[3] = nx; corner[4] = ny; corner[5] = up; }
                mesh.clipped(PLATE, hex, corners[0], corners[1], corners[2]);
                mesh.clipped(PLATE, hex, corners[0], corners[2], corners[3]);
            }
        }
        clippedPolygon(mesh, hex, PLATE, face.stream().map(point -> deck(point[0], point[1], top + PLATE_RISE, shade)).toList());
    }

    /** {@link #block}, cut to the hex: a podium's parts belong to whichever shares they stand over. */
    private static void clippedBlock(GeneratedMesh mesh, List<float[]> hex, String material, float x, float y, float rx, float ry,
          float along, float across, float bottom, float top) {
        clippedBlock(mesh, hex, material, x, y, rx, ry, along, across, bottom, top, false);
    }

    /** {@code relief}: a strip standing out of a facade on its -across side ({@link #block}). */
    private static void clippedBlock(GeneratedMesh mesh, List<float[]> hex, String material, float x, float y, float rx, float ry,
          float along, float across, float bottom, float top, boolean relief) {
        var part = new GeneratedMesh(mesh.lod);
        block(part, material, x, y, rx, ry, along, across, bottom, top, relief);
        FloatArray triangles = part.parts.get(material);
        if (triangles == null) { return; }
        int stride = RigidGlb.STRIDE;
        for (int at = 0; at < triangles.size; at += 3 * stride) {
            float[][] corner = new float[3][];
            for (int k = 0; k < 3; k++) {
                corner[k] = new float[stride];
                System.arraycopy(triangles.items, at + k * stride, corner[k], 0, stride);
            }
            mesh.clipped(material, hex, corner[0], corner[1], corner[2]);
        }
    }

    /** A corridor's block over one of its outlines: its framed walls, its coping and its roof. */
    private static void block(GeneratedMesh mesh, List<float[]> hex, List<float[]> walls, List<Float> openings, Tunnel tunnel) {
        float bottom = tunnel.foot(), top = tunnel.top();
        Point origin = tunnel.origin();
        // A height-step facade lies on the hex cut. Recess its cladding so its relief stays in this share;
        // the full-depth floor bands close the ledges up to the adjoining roof and the coping.
        var facades = facadeBoundary(walls, openings, top);
        // An open hex cut is not a roof edge. Extend it before bevelling, then let the shared hex clip trim the
        // finished cap. Insetting an already clipped sliver can invert its corners and leave overlapping faces.
        List<Float> extensions = new ArrayList<>();
        for (int edge = 0; edge < walls.size(); edge++) {
            boolean sharedCut = false;
            float[] a = walls.get(edge), b = walls.get((edge + 1) % walls.size());
            for (int direction = 0; direction < 6; direction++) {
                float[] side = side(direction);
                sharedCut |= Math.abs(a[0] * side[0] + a[1] * side[1] - side[2]) < .02f
                      && Math.abs(b[0] * side[0] + b[1] * side[1] - side[2]) < .02f;
            }
            // A docking edge is inside the hex: extending it would push the roof through the dome ring.
            extensions.add(sharedCut && openings.get(edge) >= top - EPSILON ? -2 * BEVEL : 0);
        }
        var cap = offsetOutline(walls, openings, extensions);
        var roof = roofInset(cap.points(), cap.openings(), top);
        for (int edge = 0; edge < facades.points().size(); edge++) {
            float height = facades.openings().get(edge);
            if (height >= top - EPSILON) { continue; }
            int next = (edge + 1) % facades.points().size(), before = (edge + facades.points().size() - 1) % facades.points().size();
            float[] a = facades.points().get(edge), b = facades.points().get(next);
            float length = (float) Math.hypot(b[0] - a[0], b[1] - a[1]);
            float nx = (b[1] - a[1]) / length, ny = -(b[0] - a[0]) / length;
            float wallU = (a[0] + origin.x()) * -ny + (a[1] + origin.y()) * nx, low = Math.max(bottom, height);
            face(mesh, hex, WALL, a, b, nx, ny, low, top - BEVEL_RISE, wallU / WALL_REPEAT, (wallU + length) / WALL_REPEAT);
            facadeDetails(mesh, hex, a, b, bottom <= PLINTH + EPSILON && low <= bottom + EPSILON ? Math.min(low, 2) : low,
                  top - BEVEL_RISE, facades.openings().get(before) < top - EPSILON, facades.openings().get(next) < top - EPSILON);
        }
        for (int edge = 0; edge < cap.points().size(); edge++) {
            int next = (edge + 1) % cap.points().size();
            float[] a = cap.points().get(edge), b = cap.points().get(next);
            if (cap.openings().get(edge) < top - EPSILON) {
                float phase = ((a[0] + origin.x()) * (b[0] - a[0]) + (a[1] + origin.y()) * (b[1] - a[1]))
                      / (float) Math.hypot(b[0] - a[0], b[1] - a[1]);
                coping(mesh, hex, a, b, roof.get(edge), roof.get(next), top, phase, tunnel.caps());
            } else if (roof.get(edge) == roof.get(next)) {
                // The copings on both sides meet short of a narrow open end; close the slit they leave.
                float[] tip = roof.get(edge);
                outward(mesh, PIER, hex, deck(a[0], a[1], top, 1), deck(b[0], b[1], top, 1), deck(tip[0], tip[1], top, 1));
            }
        }
        List<float[]> laid = new ArrayList<>(roof.size());
        for (float[] corner : roof) {
            float[] v = deck(corner[0], corner[1], top, 1);
            roofUV(v, origin, tunnel.roofAxis());
            laid.add(v);
        }
        clippedPolygon(mesh, hex, ROOF, laid);
        roofPlates(mesh, hex, roof, origin, tunnel.roofAxis(), top);
    }

    /** A short diagonal can disappear inside a broad coping; collapse that inset edge instead of folding it. */
    private static List<float[]> roofInset(List<float[]> outline, List<Float> openings, float top) {
        int size = outline.size();
        List<float[]> lines = new ArrayList<>(), roof = new ArrayList<>();
        boolean[] collapsed = new boolean[size];
        for (int i = 0; i < size; i++) {
            lines.add(shifted(outline.get(i), outline.get((i + 1) % size),
                  openings.get(i) >= top - EPSILON ? 0 : BEVEL));
            roof.add(outline.get(i));
        }
        for (int remaining = size; remaining >= 3; remaining--) {
            for (int i = 0; i < size; i++) {
                if (collapsed[i]) { continue; }
                int before = (i + size - 1) % size;
                while (collapsed[before]) { before = (before + size - 1) % size; }
                float[] point = offsetMeet(lines.get(before), lines.get(i), outline.get(i));
                for (int at = (before + 1) % size; ; at = (at + 1) % size) {
                    roof.set(at, point);
                    if (at == i) { break; }
                }
            }
            int folded = -1;
            for (int i = 0; i < size; i++) {
                if (collapsed[i]) { continue; }
                int next = (i + 1) % size;
                float[] a = outline.get(i), b = outline.get(next), c = roof.get(i), d = roof.get(next);
                if ((b[0] - a[0]) * (d[0] - c[0]) + (b[1] - a[1]) * (d[1] - c[1]) < -.001f) { folded = i; break; }
            }
            if (folded < 0) { break; }
            if (remaining == 3) {
                // No flat roof remains in a very narrow tip. The three coping faces meet at its interior centre.
                float[] centre = new float[2];
                for (int i = 0; i < size; i++) {
                    if (!collapsed[i]) { centre[0] += outline.get(i)[0] / 3; centre[1] += outline.get(i)[1] / 3; }
                }
                java.util.Collections.fill(roof, centre);
                break;
            }
            collapsed[folded] = true;
        }
        return roof;
    }

    /** Boxed metal coping: a vertical fascia, narrow edge chamfers and a broad flat cap with fitted joints. */
    private static void coping(GeneratedMesh mesh, List<float[]> hex, float[] a, float[] b, float[] c, float[] d,
          float top, float phase) {
        coping(mesh, hex, a, b, c, d, top, phase, List.of());
    }

    private static void coping(GeneratedMesh mesh, List<float[]> hex, float[] a, float[] b, float[] c, float[] d,
          float top, float phase, List<Cap> caps) {
        float length = (float) Math.hypot(b[0] - a[0], b[1] - a[1]);
        float tx = (b[0] - a[0]) / length, ty = (b[1] - a[1]) / length, nx = ty, ny = -tx;
        float width = (a[0] - c[0]) * nx + (a[1] - c[1]) * ny;
        float jointStart = Math.max(0, (c[0] - a[0]) * tx + (c[1] - a[1]) * ty);
        float jointEnd = Math.min(length, (d[0] - a[0]) * tx + (d[1] - a[1]) * ty);
        List<Float> joints = new ArrayList<>();
        // A joint must cross the whole rail. Keep mitered end pieces uninterrupted, with identical top/front cuts. A far
        // level's plates are whole, and its top plate the cap itself.
        boolean far = mesh.lod > 0;
        for (float at = (float) Math.floor((phase + jointStart) / 9) * 9 - phase; at < jointEnd && !far; at += 9) {
            if (at - .12f > jointStart + EPSILON && at + .12f < jointEnd - EPSILON) { joints.add(at); }
        }
        float[] fraction = { 0, 0, .12f, .88f, 1 }, z = { top - BEVEL_RISE, top - .15f, top + .25f, top + .25f, top };
        float run = 0;
        for (int band = 0; band < fraction.length - 1; band++) {
            float next = run + (float) Math.hypot(width * (fraction[band + 1] - fraction[band]), z[band + 1] - z[band]);
            Vector3 normal = new Vector3(nx * (z[band + 1] - z[band]), ny * (z[band + 1] - z[band]),
                  width * (fraction[band + 1] - fraction[band])).nor();
            float[][] corners = new float[4][];
            for (int i = 0; i < 4; i++) {
                int level = i < 2 ? band : band + 1;
                boolean end = i == 1 || i == 2;
                float[] outer = end ? b : a, inner = end ? d : c;
                float x = outer[0] + (inner[0] - outer[0]) * fraction[level];
                float y = outer[1] + (inner[1] - outer[1]) * fraction[level];
                corners[i] = vertex(x, y, z[level], normal.x, normal.y, normal.z, 1,
                      -(i < 2 ? run : next) / 12, (phase + (x - a[0]) * tx + (y - a[1]) * ty) / 12);
            }
            if (!far || band != 2) {
                outward(mesh, PIER, hex, corners[0], corners[1], corners[2]);
                outward(mesh, PIER, hex, corners[0], corners[2], corners[3]);
            }
            if (band == 0 || band == 2) {
                // Fitted front and top plates share the same joints over the dark box beam.
                List<float[]> fitted = new ArrayList<>();
                float min = Float.POSITIVE_INFINITY, max = Float.NEGATIVE_INFINITY;
                for (int k = 0; k < corners.length; k++) {
                    float[] p = corners[k].clone();
                    p[0] += normal.x * .035f; p[1] += normal.y * .035f; p[2] += normal.z * .035f;
                    if (band == 0) { p[2] += k < 2 ? .18f : -.18f; }
                    float along = (p[0] - a[0]) * tx + (p[1] - a[1]) * ty;
                    min = Math.min(min, along); max = Math.max(max, along);
                    // The joints and bolts are modeled. Keep the trim's baked edge rows off these fitted plates.
                    // U follows the member; V samples its clean middle with the same physical texel scale.
                    p[10] = (phase + along) / 12;
                    p[11] = .5f + (band == 0 ? (z[0] + z[1]) / 2 - p[2]
                          : (p[0] - a[0]) * nx + (p[1] - a[1]) * ny + width / 2) / 12;
                    fitted.add(p);
                }
                float origin = a[0] * tx + a[1] * ty;
                for (int piece = 0; piece <= joints.size(); piece++) {
                    float lo = piece == 0 ? min : joints.get(piece - 1) + .12f;
                    float hi = piece == joints.size() ? max : joints.get(piece) - .12f;
                    if (hi <= lo) { continue; }
                    var plate = fitted;
                    if (piece > 0) { plate = clip(plate, tx, ty, origin + lo, true); }
                    if (piece < joints.size()) { plate = clip(plate, tx, ty, origin + hi, false); }
                    for (int k = 1; k + 1 < plate.size(); k++) {
                        outward(mesh, HARDWARE, hex, plate.getFirst(), plate.get(k), plate.get(k + 1));
                    }
                    if (band == 0 && hi - lo > 2) {
                        for (float end : new float[] { lo + .6f, hi - .6f }) {
                            Vector3 bolt = new Vector3(a[0] + tx * end + nx * .08f, a[1] + ty * end + ny * .08f, top - 1.15f);
                            if (caps.stream().noneMatch(cap -> cap.blocks(bolt.x, bolt.y, bolt.z, .18f * 1.45f + .2f))) {
                                fastener(mesh, hex, bolt, new Vector3(nx, ny, 0), .18f);
                            }
                        }
                    } else if (band == 2) {
                        for (float[] bolt : plateBolts(plate, .18f)) {
                            if (caps.stream().noneMatch(cap -> cap.blocks(bolt[0], bolt[1], top + .295f, .18f * 1.45f + .2f))) {
                                fastener(mesh, hex, new Vector3(bolt[0], bolt[1], top + .295f), Vector3.Z, .18f);
                            }
                        }
                    }
                }
            }
            run = next;
        }
    }

    private static void roofUV(float[] vertex, Point origin, Point axis) {
        float x = vertex[0] + origin.x(), y = vertex[1] + origin.y();
        vertex[10] = (x * axis.x() + y * axis.y()) / ROOF_REPEAT;
        vertex[11] = (x * axis.y() - y * axis.x()) / ROOF_REPEAT;
    }

    private record OffsetOutline(List<float[]> points, List<Float> openings) { }

    /** The drawn cladding outline: height-step walls leave room for their relief within their own share. */
    private static OffsetOutline facadeBoundary(List<float[]> walls, List<Float> openings, float top) {
        if (openings == null) { return new OffsetOutline(walls, null); }
        return offsetOutline(walls, openings, openings.stream().map(h -> h > 0 && h < top - EPSILON ? 1.1f : 0).toList());
    }

    /** Offset each tagged edge; different offsets on a straight run meet through a short transverse return. */
    private static OffsetOutline offsetOutline(List<float[]> walls, List<Float> openings, List<Float> insets) {
        List<float[]> result = new ArrayList<>();
        List<Float> heights = new ArrayList<>();
        for (int index = 0; index < walls.size(); index++) {
            int before = (index + walls.size() - 1) % walls.size(), after = (index + 1) % walls.size();
            float[] first = shifted(walls.get(before), walls.get(index), insets.get(before));
            float[] second = shifted(walls.get(index), walls.get(after), insets.get(index));
            float firstLength = (float) Math.hypot(first[2], first[3]), secondLength = (float) Math.hypot(second[2], second[3]);
            boolean straight = Math.abs(first[2] * second[3] - first[3] * second[2]) < EPSILON * firstLength * secondLength;
            if (straight && Math.abs(insets.get(before) - insets.get(index)) > EPSILON) {
                float[] at = walls.get(index);
                result.add(new float[] { at[0] - first[3] / firstLength * insets.get(before),
                      at[1] + first[2] / firstLength * insets.get(before) });
                heights.add(Math.max(openings.get(before), openings.get(index)));
                result.add(new float[] { second[0], second[1] });
            } else {
                result.add(offsetMeet(first, second, walls.get(index)));
            }
            heights.add(openings.get(index));
        }
        return new OffsetOutline(result, heights);
    }

    /**
     * The same framed habitat facade on corridors and dome rings: window bays of equal width between its ends or, at a
     * corner, the post there, so no window is cut, and a pier on every other joint. Hex shares of a wall meet on a joint.
     */
    private static void facadeDetails(GeneratedMesh mesh, List<float[]> hex, float[] a, float[] b, float bottom, float top,
          boolean startCorner, boolean endCorner) {
        float length = (float) Math.hypot(b[0] - a[0], b[1] - a[1]);
        float first = startCorner ? WALL_POST : 0, last = length - (endCorner ? WALL_POST : 0);
        if (last - first < 1 || top - bottom < 2) { return; }
        float tx = (b[0] - a[0]) / length, ty = (b[1] - a[1]) / length;
        int bays = Math.max(1, Math.round((last - first) / WALL_BAY));
        float width = (last - first) / bays;
        for (float floor = (float) Math.floor(bottom / LEVEL) * LEVEL; floor < top; floor += LEVEL) {
            float low = Math.max(bottom, floor), high = Math.min(top, floor + LEVEL);
            if (high - low < 1) { continue; }
            // From farthest a storey is a few triangles however long.
            if (mesh.lod == LODS - 1) { storey(mesh, hex, a, tx, ty, first, last, bays, low, high, true); continue; }
            for (int bay = 0; bay < bays; bay++) {
                float middle = first + (bay + .5f) * width;
                panel(mesh, hex, false, a[0] + tx * middle, a[1] + ty * middle, tx, ty, width, low, high);
            }
        }
        for (int joint = startCorner ? 2 : 0; joint < (endCorner ? bays : bays + 2); joint += 2) {
            float at = first + Math.min(joint, bays) * width;
            facadeStrip(mesh, hex, PIER, a, tx, ty, Math.max(0, at - .6f), Math.min(length, at + .6f),
                  .35f, 1.1f, bottom, top);
        }
    }

    /**
     * A facade's storey from {@code low} to {@code high}: its floor bands from {@code from} to {@code to} along the wall
     * and the windows of its {@code bays} over their panels. {@code framed}: whether these are.
     */
    private static void storey(GeneratedMesh mesh, List<float[]> hex, float[] a, float tx, float ty, float from, float to,
          int bays, float low, float high, boolean framed) {
        facadeStrip(mesh, hex, PIER, a, tx, ty, from, to, .55f, 1.1f, low, low + .8f);
        facadeStrip(mesh, hex, PIER, a, tx, ty, from, to, .55f, 1.1f, high - .9f, high);
        facadeStrip(mesh, hex, HARDWARE, a, tx, ty, from, to, 1.06f, .08f, low + .6f, low + .76f);
        float width = (to - from) / bays;
        if (high - low < 7 || width < 3 * WALL_GAP) { return; }
        float sill = high - 5.2f, lintel = high - 2;
        // Glass sits back from the deep sill and lintel, on a dark gasket. Its bounded UVs sample a complete
        // pressure window from the habitat material rather than tiling its entire wall over each pane.
        facadeStrip(mesh, hex, PIER, a, tx, ty, from, to, .2f, .45f, sill - .35f, lintel + .35f);
        facadeStrip(mesh, hex, PIER, a, tx, ty, from, to, .5f, .7f, sill - .6f, sill);
        facadeStrip(mesh, hex, PIER, a, tx, ty, from, to, .5f, .7f, lintel, lintel + .6f);
        facadeStrip(mesh, hex, HARDWARE, a, tx, ty, from, to, .88f, .08f, sill - .22f, sill - .08f);
        if (mesh.lod == LODS - 1) {
            // From farthest the windows are one band, a window a bay.
            window(mesh, hex, a, tx, ty, from, to, 0, bays, sill, lintel);
            return;
        }
        for (int bay = 0; bay < bays; bay++) {
            float open = from + bay * width + WALL_GAP, close = open + width - 2 * WALL_GAP;
            window(mesh, hex, a, tx, ty, open, close, 0, 1, sill, lintel);
            // The panel's frame is under a third of a pixel wide where the middle level starts.
            if (framed && mesh.lod == 0 && sill - low > 3.8f) { frame(mesh, hex, a, tx, ty, open, close, low + .95f, sill - .85f); }
        }
    }

    /** Window glass on a facade from {@code from} to {@code to} along it, between sill and lintel; its texture from u0 to u1. */
    private static void window(GeneratedMesh mesh, List<float[]> hex, float[] a, float tx, float ty, float from, float to,
          float u0, float u1, float sill, float lintel) {
        float x0 = a[0] + tx * from + ty * .44f, y0 = a[1] + ty * from - tx * .44f;
        float x1 = a[0] + tx * to + ty * .44f, y1 = a[1] + ty * to - tx * .44f;
        float[] v0 = vertex(x0, y0, sill, ty, -tx, 0, 1, u0, 1), v1 = vertex(x1, y1, sill, ty, -tx, 0, 1, u1, 1);
        float[] v2 = vertex(x1, y1, lintel, ty, -tx, 0, 1, u1, 0), v3 = vertex(x0, y0, lintel, ty, -tx, 0, 1, u0, 0);
        mesh.clipped(WINDOW, hex, v0, v1, v2); mesh.clipped(WINDOW, hex, v0, v2, v3);
    }

    /** A strip of facade relief, measured along its wall and out from its surface. */
    private static void facadeStrip(GeneratedMesh mesh, List<float[]> hex, String material, float[] a, float tx, float ty,
          float from, float to, float out, float depth, float bottom, float top) {
        if (to - from < EPSILON || top - bottom < EPSILON) { return; }
        float middle = (from + to) / 2;
        clippedBlock(mesh, hex, material, a[0] + tx * middle + ty * out, a[1] + ty * middle - tx * out,
              tx, ty, (to - from) / 2, depth / 2, bottom, top, true);
    }

    /** Small physical lips and fasteners frame the neutral panel beneath each pressure window. */
    private static void frame(GeneratedMesh mesh, List<float[]> hex, float[] a, float tx, float ty, float from, float to,
          float bottom, float top) {
        for (float edge : new float[] { from, to }) {
            facadeStrip(mesh, hex, PIER, a, tx, ty, edge - .09f, edge + .09f, .16f, .18f, bottom, top);
        }
        for (float z : new float[] { bottom, top - .13f }) {
            facadeStrip(mesh, hex, HARDWARE, a, tx, ty, from, to, .21f, .10f, z, z + .13f);
            for (float edge : new float[] { from + .35f, to - .35f }) {
                fastener(mesh, hex, new Vector3(a[0] + tx * edge + ty * .28f, a[1] + ty * edge - tx * .28f, z + .07f),
                      new Vector3(ty, -tx, 0), .12f);
            }
        }
    }

    private record Stem(List<float[]> outline, Point normal, float[] from, float[] to, float bottom) { }

    private record ChamferShape(List<float[]> profile, List<Stem> stems, List<float[]> collar, float bottom) { }

    private static ChamferShape chamferShape(Corner corner) {
        Chamfer cut = corner.chamfer();
        Point a = cut.a(), b = cut.b();
        float[] first = { a.x() + cut.normal().y() * 2.2f, a.y() - cut.normal().x() * 2.2f };
        float[] last = { b.x() - cut.side().y() * 2.2f, b.y() + cut.side().x() * 2.2f };
        float[] pa = { a.x(), a.y() }, pb = { b.x(), b.y() };
        List<float[]> profile = counterClockwise(List.of(
              new float[] { first[0] + cut.normal().x() * 1.2f, first[1] + cut.normal().y() * 1.2f },
              meet(shifted(first, pa, -1.2f), shifted(pa, pb, -1.2f)),
              meet(shifted(pa, pb, -1.2f), shifted(pb, last, -1.2f)),
              new float[] { last[0] + cut.side().x() * 1.2f, last[1] + cut.side().y() * 1.2f },
              new float[] { last[0] - cut.side().x() * 1.2f, last[1] - cut.side().y() * 1.2f },
              new float[] { first[0] - cut.normal().x() * 1.2f, first[1] - cut.normal().y() * 1.2f }));
        float upperBottom = Math.max(corner.bottom(), cut.bottom());
        // The upper facade steps in at an attached lower roof; its original ground corner remains farther out.
        float[] lowerCorner = cornerPoint(new float[] { cut.at().x(), cut.at().y() }, cut.normal(), cut.side(),
              cut.firstBottom() > corner.bottom() + EPSILON ? 1.1f : 0, cut.sideBottom() > corner.bottom() + EPSILON ? 1.1f : 0);
        var transition = new FloatArray();
        for (float[] p : profile) { transition.add(p[0], p[1]); }
        List<Stem> stems = new ArrayList<>();
        // A tier cut rests on a lower roof. Its exterior return continues down the original flat wall to ground.
        for (int arm = 0; arm < 2; arm++) {
            Point normal = arm == 0 ? cut.normal() : cut.side();
            float bottom = Math.max(corner.bottom(), arm == 0 ? cut.firstBottom() : cut.sideBottom());
            if (bottom >= upperBottom - EPSILON) { continue; }
            float[] end = arm == 0 ? first : last;
            var stem = counterClockwise(List.of(
                  new float[] { lowerCorner[0] + normal.x() * 1.2f, lowerCorner[1] + normal.y() * 1.2f },
                  new float[] { end[0] + normal.x() * 1.2f, end[1] + normal.y() * 1.2f },
                  new float[] { end[0] - normal.x() * 1.2f, end[1] - normal.y() * 1.2f },
                  new float[] { lowerCorner[0] - normal.x() * 1.2f, lowerCorner[1] - normal.y() * 1.2f }));
            for (float[] p : stem) { transition.add(p[0], p[1]); }
            stems.add(new Stem(stem, normal, lowerCorner, end, bottom));
        }
        List<float[]> collar = new ArrayList<>();
        if (!stems.isEmpty()) {
            // One fitted collar closes the transition from the full ground stem to the clipped upper return.
            var hull = ConvexHull.of(transition);
            for (int i = 0; i < hull.length; i += 2) { collar.add(new float[] { hull[i], hull[i + 1] }); }
        }
        return new ChamferShape(profile, List.copyOf(stems), collar, upperBottom);
    }

    private static List<Cap> chamferCaps(ChamferShape shape, float top) {
        List<Cap> caps = new ArrayList<>(postCaps(shape.profile(), shape.bottom(), top, .4f, .4f));
        for (Stem stem : shape.stems()) { caps.add(cap(stem.outline(), stem.bottom(), stem.bottom() + .7f, .4f)); }
        if (!shape.collar().isEmpty()) { caps.add(cap(shape.collar(), shape.bottom() - .3f, shape.bottom() + .35f, .18f)); }
        return List.copyOf(caps);
    }

    /** A corner housing wraps both walls: its broad faces and their lamps follow the walls, not their bisector. */
    private static void chamferPost(GeneratedMesh mesh, List<float[]> hex, Corner corner, float top) {
        Chamfer cut = corner.chamfer();
        var shape = chamferShape(corner);
        var profile = shape.profile();
        float upperBottom = shape.bottom();
        prism(mesh, hex, PIER, profile, upperBottom, top, profile.size());
        for (Cap cap : chamferCaps(shape, top)) { postCap(mesh, hex, cap); }
        for (Stem stem : shape.stems()) {
            prism(mesh, hex, PIER, stem.outline(), stem.bottom(), upperBottom, stem.outline().size());
            float[] from = stem.from(), to = stem.to();
            float length = (float) Math.hypot(to[0] - from[0], to[1] - from[1]);
            postDetails(mesh, hex, new float[] { (from[0] + to[0]) / 2, (from[1] + to[1]) / 2 },
                  -stem.normal().y(), stem.normal().x(), 0, stem.bottom(), upperBottom, 1.2f, length / 2,
                  corner.external(), false, true);
        }
        // One housing spans the diagonal and its short returns, with fixtures on its three exposed faces.
        for (int edge = 0; edge < 3; edge++) {
            float[] p = profile.get(edge), q = profile.get(edge + 1);
            float length = (float) Math.hypot(q[0] - p[0], q[1] - p[1]);
            float tx = (q[0] - p[0]) / length, ty = (q[1] - p[1]) / length;
            float bottom = Math.max(corner.bottom(), edge == 0 ? cut.firstBottom() : edge == 2 ? cut.sideBottom() : cut.bottom());
            postDetails(mesh, hex, new float[] { (p[0] + q[0]) / 2, (p[1] + q[1]) / 2 }, tx, ty,
                  0, upperBottom, top, 0, length / 2, corner.external(), true, bottom >= upperBottom - EPSILON);
        }
    }

    private record CornerProfile(List<float[]> outline, float turn, float high, float low, float bevel, float cut) { }

    private static CornerProfile cornerProfile(float[] at, Point first, Point second) {
        float turn = first.x() * second.y() - first.y() * second.x();
        // Keep a fixed physical face width: shallow changes of wall direction must not stretch a post into a fin.
        float span = 5.0f * Math.abs(turn), high = turn > 0 ? 1.6f : Math.max(1.6f, span - .65f);
        float low = high - span, back = Math.min(low, -.5f), bevel = Math.min(.2f, span * .12f);
        // Cut the inward nose back to a broad face, matching a flat support's 4.4-unit face where it fits.
        float cut = turn > 0 ? bevel : Math.min(span - 2 * bevel,
              2.2f * (float) Math.hypot(first.x() - second.x(), first.y() - second.y()));
        List<float[]> outline = new ArrayList<>();
        for (float[] p : new float[][] { { back + bevel, back }, { high - bevel, back }, { high, low + bevel },
              { high, high - cut }, { high - cut, high }, { low + bevel, high }, { back, high - bevel }, { back, back + bevel } }) {
            outline.add(cornerPoint(at, first, second, p[0], p[1]));
        }
        return new CornerProfile(counterClockwise(outline), turn, high, low, bevel, cut);
    }

    /** External housings follow both walls; inward housings have one flat front across the corner. */
    private static List<Cap> cornerPost(GeneratedMesh mesh, List<float[]> hex, float[] at, Point first, Point second,
          float bottom, float top, boolean marker) {
        if (Math.abs(first.x() * second.y() - first.y() * second.x()) < .01f) { return List.of(); }
        var shape = cornerProfile(at, first, second);
        var outline = shape.outline();
        float turn = shape.turn(), high = shape.high(), low = shape.low(), bevel = shape.bevel(), cut = shape.cut();
        var caps = postCaps(outline, bottom, top, .65f, .5f);
        prism(mesh, hex, PIER, outline, bottom, top, outline.size());
        var collar = grown(outline, .18f);
        for (Cap cap : caps) { postCap(mesh, hex, cap); }
        for (float z = (float) Math.ceil((bottom + 1) / LEVEL) * LEVEL; z < top - 1 && mesh.lod == 0; z += LEVEL) {
            prism(mesh, hex, PIER, collar, z - .3f, z + .3f, collar.size());
        }
        if (turn < 0) {
            float[] a = cornerPoint(at, first, second, high, high - cut);
            float[] b = cornerPoint(at, first, second, high - cut, high);
            float[] centre = { (a[0] + b[0]) / 2, (a[1] + b[1]) / 2 };
            float half = (float) Math.hypot(b[0] - a[0], b[1] - a[1]) / 2;
            Vector3 normal = new Vector3(first.x() + second.x(), first.y() + second.y(), 0).nor();
            postDetails(mesh, hex, centre, -normal.y, normal.x, 0, bottom, top, 0, half, false);
            return caps;
        }
        for (int face = 0; face < 2; face++) {
            Point normal = face == 0 ? first : second;
            float[] a = cornerPoint(at, first, second, face == 0 ? high : low + bevel, face == 0 ? low + bevel : high);
            float[] b = cornerPoint(at, first, second, face == 0 ? high : high - bevel, face == 0 ? high - bevel : high);
            float[] centre = { (a[0] + b[0]) / 2, (a[1] + b[1]) / 2 };
            float half = (float) Math.hypot(b[0] - a[0], b[1] - a[1]) / 2;
            postDetails(mesh, hex, centre, -normal.y(), normal.x(), 0, bottom, top, 0, half, marker);
        }
        return caps;
    }

    private static float[] cornerPoint(float[] at, Point first, Point second, float a, float b) {
        float cross = first.x() * second.y() - first.y() * second.x();
        return new float[] { at[0] + (a * second.y() - first.y() * b) / cross,
              at[1] + (first.x() * b - a * second.x()) / cross };
    }

    /** A projecting armored shoe/capital with a sloping shoulder and a fitted lighter top plate. */
    private static void postCap(GeneratedMesh mesh, List<float[]> hex, List<float[]> outline, float bottom, float top,
          float growth) {
        postCap(mesh, hex, cap(outline, bottom, top, growth));
    }

    private static Cap cap(List<float[]> profile, float bottom, float top, float growth) {
        return new Cap(points(grown(counterClockwise(profile), growth)), bottom, top, points(profile));
    }

    private static List<Point> points(List<float[]> outline) {
        return outline.stream().map(p -> new Point(p[0], p[1])).toList();
    }

    private static List<float[]> coordinates(List<Point> outline) {
        return outline.stream().map(p -> new float[] { p.x(), p.y() }).toList();
    }

    private static List<Cap> postCaps(List<float[]> profile, float bottom, float top, float footGrowth, float headGrowth) {
        return List.of(cap(profile, bottom, bottom + .7f, footGrowth), cap(profile, top, top + BEVEL_RISE + .4f, headGrowth));
    }

    private static List<Cap> supportCaps(Corner corner, float top) {
        if (corner.chamfer() != null) { return chamferCaps(chamferShape(corner), top); }
        float[] at = { corner.at().x(), corner.at().y() };
        if (corner.flat()) {
            return postCaps(facadeProfile(at, -corner.normal().y(), corner.normal().x(), 1.3f), corner.bottom(), top, .5f, .5f);
        }
        return postCaps(cornerProfile(at, corner.normal(), corner.side()).outline(), corner.bottom(), top, .65f, .5f);
    }

    private static void postCap(GeneratedMesh mesh, List<float[]> hex, Cap cap) {
        var outline = coordinates(cap.profile());
        var outer = coordinates(cap.outline());
        float bottom = cap.bottom(), top = cap.top();
        // From far a cap is a block under its plate, the plate over its whole top; a foot's is too low to show.
        boolean far = mesh.lod > 0;
        if (far && top - bottom < 1) { return; }
        var inner = parapets(outer, .3f);
        var plate = parapets(inner, .28f);
        // Orient the finish with the cap, not the board. A relative tolerance keeps equivalent edges stable.
        int longest = 0;
        float lengthSquared = 0;
        for (int edge = 0; edge < outline.size(); edge++) {
            float[] a = outline.get(edge), b = outline.get((edge + 1) % outline.size());
            float squared = (b[0] - a[0]) * (b[0] - a[0]) + (b[1] - a[1]) * (b[1] - a[1]);
            if (squared > lengthSquared * 1.001f) { longest = edge; lengthSquared = squared; }
        }
        float[] start = outline.get(longest), end = outline.get((longest + 1) % outline.size());
        float tx = (end[0] - start[0]) / (float) Math.sqrt(lengthSquared);
        float ty = (end[1] - start[1]) / (float) Math.sqrt(lengthSquared);
        float minU = Float.POSITIVE_INFINITY, maxU = Float.NEGATIVE_INFINITY;
        float minV = Float.POSITIVE_INFINITY, maxV = Float.NEGATIVE_INFINITY;
        for (float[] p : inner) {
            float x = p[0] - start[0], y = p[1] - start[1];
            float u = x * tx + y * ty, v = x * ty - y * tx;
            minU = Math.min(minU, u); maxU = Math.max(maxU, u);
            minV = Math.min(minV, v); maxV = Math.max(maxV, v);
        }
        float centreU = (minU + maxU) / 2, centreV = (minV + maxV) / 2;
        // Large transition collars also stay between the texture's baked seam/bolt rows, without stretching texels.
        float repeat = Math.max(12, (maxV - minV) / .8f);
        float shoulder = far ? top : Math.max(bottom, top - .4f);
        prism(mesh, hex, PIER, outer, bottom, shoulder, outer.size());
        for (int edge = 0; edge < outer.size() && !far; edge++) {
            int next = (edge + 1) % outer.size();
            float[] a = outer.get(edge), b = outer.get(next), c = inner.get(edge), d = inner.get(next);
            float length = (float) Math.hypot(b[0] - a[0], b[1] - a[1]);
            float nx = (b[1] - a[1]) / length, ny = (a[0] - b[0]) / length;
            Vector3 normal = new Vector3(nx * (top - shoulder), ny * (top - shoulder), .3f).nor();
            float slope = (float) Math.hypot(.3f, top - shoulder);
            float[] v0 = vertex(a[0], a[1], shoulder, normal.x, normal.y, normal.z, 1, 0, .5f + slope / (2 * repeat));
            float[] v1 = vertex(b[0], b[1], shoulder, normal.x, normal.y, normal.z, 1, length / repeat, .5f + slope / (2 * repeat));
            float[] v2 = vertex(d[0], d[1], top, normal.x, normal.y, normal.z, 1,
                  ((d[1] - a[1]) * nx - (d[0] - a[0]) * ny) / repeat, .5f - slope / (2 * repeat));
            float[] v3 = vertex(c[0], c[1], top, normal.x, normal.y, normal.z, 1,
                  ((c[1] - a[1]) * nx - (c[0] - a[0]) * ny) / repeat, .5f - slope / (2 * repeat));
            outward(mesh, HARDWARE, hex, v0, v1, v2); outward(mesh, HARDWARE, hex, v0, v2, v3);
        }
        for (boolean inset : far ? new boolean[] { true } : new boolean[] { false, true }) {
            List<float[]> laid = new ArrayList<>();
            for (float[] p : inset ? (far ? outer : plate) : inner) {
                float x = p[0] - start[0], y = p[1] - start[1];
                laid.add(vertex(p[0], p[1], top + (inset ? .035f : 0), 0, 0, 1, 1,
                      .5f + (x * tx + y * ty - centreU) / repeat, .5f + (x * ty - y * tx - centreV) / repeat));
            }
            clippedPolygon(mesh, hex, inset ? HARDWARE : PIER, laid);
        }
        for (float[] at : plateBolts(plate, .18f)) {
            fastener(mesh, hex, new Vector3(at[0], at[1], top + .045f), Vector3.Z, .18f);
        }
    }

    /** Fasteners follow the fitted plate's corners, with whole washers inside and one bolt per small chamfer. */
    private static List<float[]> plateBolts(List<float[]> plate, float radius) {
        var outline = counterClockwise(plate);
        var inset = outline;
        float clearance = radius * 1.45f + .2f;
        for (int edge = 0; edge < outline.size() && !inset.isEmpty(); edge++) {
            float[] a = outline.get(edge), b = outline.get((edge + 1) % outline.size());
            float length = (float) Math.hypot(b[0] - a[0], b[1] - a[1]);
            if (length < EPSILON) { continue; }
            float nx = (b[1] - a[1]) / length, ny = (a[0] - b[0]) / length;
            inset = clip(inset, nx, ny, nx * a[0] + ny * a[1] - clearance, false);
        }
        if (inset.isEmpty()) { return List.of(); }
        // Group adjoining short bevel edges as a whole, including the wraparound, rather than skipping vertex indices.
        float spacing = radius * 3.6f;
        int first = 0, size = inset.size();
        for (; first < size; first++) {
            float[] a = inset.get(first), b = inset.get((first + 1) % size);
            if (Math.hypot(b[0] - a[0], b[1] - a[1]) >= spacing) { break; }
        }
        List<float[]> bolts = new ArrayList<>();
        int index = (first + 1) % size, remaining = size;
        while (remaining > 0) {
            float x = 0, y = 0;
            int count = 0;
            float[] start = inset.get(index), end = start;
            do {
                float[] at = inset.get(index), next = inset.get((index + 1) % size);
                end = at;
                x += at[0]; y += at[1]; count++; remaining--; index = (index + 1) % size;
                if (Math.hypot(next[0] - at[0], next[1] - at[1]) >= spacing) { break; }
            } while (remaining > 0);
            // A narrow cap can connect two valid corner bolts through a short intermediate bevel vertex.
            if (count > 2 && Math.hypot(end[0] - start[0], end[1] - start[1]) >= spacing) {
                bolts.add(start); bolts.add(end);
            } else {
                bolts.add(new float[] { x / count, y / count });
            }
        }
        return bolts;
    }

    private static List<float[]> facadeProfile(float[] a, float tx, float ty, float front) {
        float[][] profile = { { -2.8f, -.5f }, { -2.8f, front - .5f }, { -2.2f, front },
              { 2.2f, front }, { 2.8f, front - .5f }, { 2.8f, -.5f } };
        List<float[]> outline = new ArrayList<>();
        for (float[] p : profile) {
            outline.add(new float[] { a[0] + tx * p[0] + ty * p[1], a[1] + ty * p[0] - tx * p[1] });
        }
        return outline;
    }

    private static List<Cap> facadePost(GeneratedMesh mesh, List<float[]> hex, float[] a, float tx, float ty,
          float bottom, float top, float front, boolean marker) {
        var outline = facadeProfile(a, tx, ty, front);
        var caps = postCaps(outline, bottom, top, .5f, .5f);
        prism(mesh, hex, PIER, outline, bottom, top, outline.size());
        float collar = (front - .35f) / 2, depth = front + .65f;
        for (Cap cap : caps) { postCap(mesh, hex, cap); }
        for (float z = (float) Math.ceil((bottom + 1) / LEVEL) * LEVEL; z < top - 1; z += LEVEL) {
            facadeStrip(mesh, hex, PIER, a, tx, ty, -2.95f, 2.95f, collar, depth, z - .3f, z + .3f);
        }
        postDetails(mesh, hex, a, tx, ty, 0, bottom, top, front, 2.2f, marker);
        return caps;
    }

    /** The same inset panels, luminous lenses and fastening plates on every exposed corner and ring pier. */
    private static void postDetails(GeneratedMesh mesh, List<float[]> hex, float[] a, float tx, float ty, float at,
          float bottom, float top, float front, float half, boolean marker) {
        postDetails(mesh, hex, a, tx, ty, at, bottom, top, front, half, marker, true, true);
    }

    private static void postDetails(GeneratedMesh mesh, List<float[]> hex, float[] a, float tx, float ty, float at,
          float bottom, float top, float front, float half, boolean marker, boolean headLamp, boolean footLamp) {
        for (float floor = (float) Math.floor(bottom / LEVEL) * LEVEL; floor < top; floor += LEVEL) {
            float low = Math.max(bottom, floor), high = Math.min(top, floor + LEVEL);
            if (high - low < 6) { continue; }
            float panelLow = low + (footLamp && low <= bottom + EPSILON ? 2.1f : .75f);
            float panelHigh = high - (headLamp && high >= top - EPSILON ? 3.2f : .8f);
            if (mesh.lod == LODS - 1) { inset(mesh, hex, a, tx, ty, at, panelLow, panelHigh, front, half); }
            else { panel(mesh, hex, true, a[0] + tx * at + ty * front, a[1] + ty * at - tx * front, tx, ty, 2 * half, panelLow, panelHigh); }
        }
        if (top - bottom < 5) { return; }
        // Each exposed face has one head lamp and one small foot lamp, never another lamp at every storey.
        // External corners use larger amber head lenses. Foot markers are always small and white.
        for (boolean head : new boolean[] { true, false }) {
            if (head ? !headLamp : !footLamp) { continue; }
            float width = head ? half * (marker ? .55f : .45f) : half * .12f;
            float low = head ? top - (marker ? 2.5f : 1.95f) : bottom + .9f;
            float high = head ? top - 1.2f : bottom + 1.4f;
            facadeStrip(mesh, hex, HARDWARE, a, tx, ty, at - width - .2f, at + width + .2f,
                  front + .05f, .08f, low - .2f, high + .2f);
            facadeStrip(mesh, hex, PIER, a, tx, ty, at - width - .07f, at + width + .07f,
                  front + .1f, .02f, low - .07f, high + .07f);
            // The lens samples its complete bounded texture, including the darker amber rim and pale luminous core.
            float[][] lens = new float[4][];
            for (int corner = 0; corner < 4; corner++) {
                boolean right = corner == 1 || corner == 2, upper = corner >= 2;
                float across = at + (right ? width : -width);
                lens[corner] = vertex(a[0] + tx * across + ty * (front + .135f),
                      a[1] + ty * across - tx * (front + .135f), upper ? high : low,
                      ty, -tx, 0, 1, right ? 1 : 0, upper ? 0 : 1);
            }
            String material = head && marker ? MARKER : LIGHT;
            outward(mesh, material, hex, lens[0], lens[1], lens[2]);
            outward(mesh, material, hex, lens[0], lens[2], lens[3]);
        }
    }

    /** The panel set into a storey of a post between its rails, with a bolt off each corner. */
    private static void inset(GeneratedMesh mesh, List<float[]> hex, float[] a, float tx, float ty, float at,
          float low, float high, float front, float half) {
        facadeStrip(mesh, hex, HARDWARE, a, tx, ty, at - half * .50f, at + half * .50f, front + .025f, .04f, low, high);
        for (float side : new float[] { -.60f, .60f }) {
            facadeStrip(mesh, hex, PIER, a, tx, ty, at + half * (side - .075f), at + half * (side + .075f),
                  front + .23f, .35f, low, high);
            facadeStrip(mesh, hex, HARDWARE, a, tx, ty, at + half * (side - .025f), at + half * (side + .025f),
                  front + .405f, .025f, low + .35f, high - .35f);
        }
        for (float end : new float[] { low, high - .35f }) {
            facadeStrip(mesh, hex, PIER, a, tx, ty, at - half * .675f, at + half * .675f, front + .23f, .35f, end, end + .35f);
        }
        for (float z : new float[] { low - .35f, high + .3f }) {
            for (float offset : new float[] { -half * .7f, half * .7f }) {
                fastener(mesh, hex, new Vector3(a[0] + tx * (at + offset) + ty * (front + .08f),
                      a[1] + ty * (at + offset) - tx * (front + .08f), z), new Vector3(ty, -tx, 0), .18f);
            }
        }
    }

    private static void surfacePlate(GeneratedMesh mesh, List<float[]> hex, String material, Vector3 centre,
          Vector3 right, Vector3 up, float halfWidth, float halfHeight) {
        if (mesh.lod > 0) { return; }
        Vector3 normal = new Vector3(right).crs(up).nor();
        float[][] corners = new float[4][];
        for (int i = 0; i < 4; i++) {
            float u = i == 0 || i == 3 ? -1 : 1, v = i < 2 ? -1 : 1;
            Vector3 p = new Vector3(centre).mulAdd(right, u * halfWidth).mulAdd(up, v * halfHeight);
            corners[i] = vertex(p.x, p.y, p.z, normal.x, normal.y, normal.z, 1,
                  .5f + u * halfWidth / 12, .5f + v * halfHeight / 12);
        }
        outward(mesh, material, hex, corners[0], corners[1], corners[2]);
        outward(mesh, material, hex, corners[0], corners[2], corners[3]);
    }

    /** A bolt belongs whole to the hex its centre lies in. */
    private static void fastener(GeneratedMesh mesh, List<float[]> hex, Vector3 centre, Vector3 normal, float radius) {
        if (mesh.lod > 0 || hex != null && !GeneratedMesh.inside(hex, centre.x, centre.y)) { return; }
        boolean up = normal.z > .9999f;
        // An instance only turns about the upright axis, so those on a sloping shoulder stay in the mesh.
        if (!up && Math.abs(normal.z) > .0001f) { bolt(mesh, centre, normal, radius); return; }
        mesh.bolts.add(new GeneratedMesh.Bolt(new Vector3(centre), up ? 0 : (float) Math.atan2(normal.y, normal.x),
              new GeneratedMesh.Head(radius, up)));
    }

    private static void bolt(GeneratedMesh mesh, Vector3 centre, Vector3 normal, float radius) {
        Vector3 right = new Vector3(normal).crs(Math.abs(normal.z) < .9f ? Vector3.Z : Vector3.X).nor();
        Vector3 up = new Vector3(normal).crs(right).nor();
        Vector3 head = new Vector3(centre).mulAdd(normal, radius * .45f);
        float[] middle = vertex(head.x, head.y, head.z, normal.x, normal.y, normal.z, 1, 0, 0);
        float[] washer = vertex(centre.x, centre.y, centre.z, normal.x, normal.y, normal.z, .14f, 0, 0);
        for (int i = 0; i < 6; i++) {
            Vector3[] base = new Vector3[2], raised = new Vector3[2];
            float[][] rim = new float[2][], edge = new float[2][];
            for (int j = 0; j < 2; j++) {
                double angle = (i + j) * Math.PI / 3;
                Vector3 radial = new Vector3(right).scl((float) Math.cos(angle)).mulAdd(up, (float) Math.sin(angle));
                Vector3 p = new Vector3(centre).mulAdd(radial, radius * 1.45f);
                rim[j] = vertex(p.x, p.y, p.z, normal.x, normal.y, normal.z, .14f, 0, 0);
                base[j] = new Vector3(centre).mulAdd(radial, radius).mulAdd(normal, .01f);
                raised[j] = new Vector3(head).mulAdd(radial, radius * .72f);
                p = raised[j];
                edge[j] = vertex(p.x, p.y, p.z, normal.x, normal.y, normal.z, 1,
                      (float) Math.cos(angle) * radius / 12, (float) Math.sin(angle) * radius / 12);
            }
            outward(mesh, HARDWARE, null, washer, rim[0], rim[1]);
            Vector3 bevel = new Vector3(base[1]).sub(base[0]).crs(new Vector3(raised[1]).sub(base[0])).nor();
            float[][] side = new float[4][];
            Vector3[] points = { base[0], base[1], raised[1], raised[0] };
            for (int j = 0; j < 4; j++) {
                Vector3 p = points[j];
                side[j] = vertex(p.x, p.y, p.z, bevel.x, bevel.y, bevel.z, 1, 0, 0);
            }
            outward(mesh, HARDWARE, null, side[0], side[1], side[2]);
            outward(mesh, HARDWARE, null, side[0], side[2], side[3]);
            outward(mesh, HARDWARE, null, middle, edge[0], edge[1]);
        }
    }

    /**
     * A wall from a to b between two heights, facing (nx, ny), cut to the hex unless that is null; its texture from
     * {@code u0} to {@code u1} along it, one repeat per {@link #WALL_REPEAT} up it.
     */
    private static void face(GeneratedMesh mesh, List<float[]> hex, String material, float[] a, float[] b, float nx, float ny,
          float bottom, float top, float u0, float u1) {
        float[] a0 = vertex(a[0], a[1], bottom, nx, ny, 0, contact(0), u0, -bottom / WALL_REPEAT);
        float[] b0 = vertex(b[0], b[1], bottom, nx, ny, 0, contact(0), u1, -bottom / WALL_REPEAT);
        float[] b1 = vertex(b[0], b[1], top, nx, ny, 0, 1, u1, -top / WALL_REPEAT);
        float[] a1 = vertex(a[0], a[1], top, nx, ny, 0, 1, u0, -top / WALL_REPEAT);
        // Wound to face (nx, ny): a0, b0, b1 faces the right of a to b.
        float[][] corners = (b[1] - a[1]) * nx - (b[0] - a[0]) * ny > 0
              ? new float[][] { a0, b0, b1, a1 } : new float[][] { b0, a0, a1, b1 };
        if (hex == null) {
            mesh.quad(material, corners[0], corners[1], corners[2], corners[3]);
        } else {
            mesh.clipped(material, hex, corners[0], corners[1], corners[2]);
            mesh.clipped(material, hex, corners[0], corners[2], corners[3]);
        }
        if (material.equals(WALL)) {
            // Annex and podium facades use the same solid inward backing as the modular kits. Every level keeps it: where
            // a corridor meets a podium or a gate's passage cuts a facade, the backing is what closes the shell.
            double[] p = { corners[0][0], corners[0][1] }, q = { corners[1][0], corners[1][1] };
            var wall = new KitOutline.Wall(p, q, KitOutline.End.OPEN, KitOutline.End.OPEN, List.of(), false);
            var body = new GeneratedMesh();
            KitOutline.wallBody(body, wall, List.of(wall), bottom, top, 0, 2);
            List<GeneratedMesh.Keep> cuts = new ArrayList<>();
            if (hex != null) {
                for (int i = 0; i < hex.size(); i++) {
                    float[] first = hex.get(i), next = hex.get((i + 1) % hex.size());
                    cuts.add((x, y) -> (next[0] - first[0]) * (y - first[1]) - (next[1] - first[1]) * (x - first[0]));
                }
            }
            mesh.add(body.clipped(cuts));
        }
    }

    /** A strut standing proud of the glass: its outer face and, but at the farthest level, its two sides. */
    private static void strut(GeneratedMesh mesh, List<float[]> hex, Dome dome, Vector3 a, Vector3 b, float gauge, int lod) {
        Vector3 along = new Vector3(b).sub(a);
        float length = along.len();
        along.scl(1 / length);
        Vector3 out = dome.normal(new Vector3(a).add(b).scl(.5f));
        Vector3 side = new Vector3(along).crs(out).nor().scl(STRUT_WIDTH * gauge / 2);
        Vector3 rise = new Vector3(out).scl(STRUT_OUT), sink = new Vector3(out).scl(-STRUT_IN);
        quad(mesh, hex, a, b, new Vector3(side).add(rise), new Vector3(side).scl(-1).add(rise), out, length);
        if (lod == LODS - 1) { return; }
        Vector3 right = new Vector3(side).nor(), left = new Vector3(right).scl(-1);
        quad(mesh, hex, a, b, new Vector3(side).add(sink), new Vector3(side).add(rise), right, length);
        quad(mesh, hex, a, b, new Vector3(side).scl(-1).add(rise), new Vector3(side).scl(-1).add(sink), left, length);
    }

    /** A strut face from a to b between two offsets, wound to face {@code normal}. */
    private static void quad(GeneratedMesh mesh, List<float[]> hex, Vector3 a, Vector3 b, Vector3 first, Vector3 second,
          Vector3 normal, float length) {
        Vector3 a0 = new Vector3(a).add(first), b0 = new Vector3(b).add(first);
        Vector3 b1 = new Vector3(b).add(second), a1 = new Vector3(a).add(second);
        float[][] corners = {
              vertex(a0.x, a0.y, a0.z, normal.x, normal.y, normal.z, 1, 0, 0),
              vertex(b0.x, b0.y, b0.z, normal.x, normal.y, normal.z, 1, length / 12, 0),
              vertex(b1.x, b1.y, b1.z, normal.x, normal.y, normal.z, 1, length / 12, .1f),
              vertex(a1.x, a1.y, a1.z, normal.x, normal.y, normal.z, 1, 0, .1f) };
        Vector3 facing = new Vector3(b0).sub(a0).crs(new Vector3(b1).sub(a0));
        if (facing.dot(normal) < 0) {
            mesh.clipped(FRAME, hex, corners[0], corners[3], corners[2]);
            mesh.clipped(FRAME, hex, corners[0], corners[2], corners[1]);
        } else {
            mesh.clipped(FRAME, hex, corners[0], corners[1], corners[2]);
            mesh.clipped(FRAME, hex, corners[0], corners[2], corners[3]);
        }
    }

    /** The ring beam the dome's struts stand on, a low box round its foot. */
    private static void ring(GeneratedMesh mesh, List<float[]> hex, Dome dome, int lod) {
        // The farthest level's in half the segments, round the nearer ones' rather than inside them.
        boolean farthest = lod == LODS - 1;
        int segments = farthest ? Math.max(12, dome.frequency() * 5) : Math.max(24, dome.frequency() * 10);
        float grow = farthest ? 1 / (float) Math.cos(Math.PI / segments) : 1;
        float inner = (dome.radius() - 1.4f) * grow, outer = (dome.radius() + 1.4f) * grow, bottom = dome.ring(), top = dome.ring() + 2.4f;
        for (int segment = 0; segment < segments; segment++) {
            double a = 2 * Math.PI * segment / segments, b = 2 * Math.PI * (segment + 1) / segments;
            float ca = (float) Math.cos(a), sa = (float) Math.sin(a), cb = (float) Math.cos(b), sb = (float) Math.sin(b);
            float u0 = (float) (a * dome.radius() / 12), u1 = (float) (b * dome.radius() / 12);
            float x = dome.x(), y = dome.y();
            float[] oa0 = vertex(x + outer * ca, y + outer * sa, bottom, ca, sa, 0, .8f, u0, 0);
            float[] ob0 = vertex(x + outer * cb, y + outer * sb, bottom, cb, sb, 0, .8f, u1, 0);
            float[] ob1 = vertex(x + outer * cb, y + outer * sb, top, cb, sb, 0, 1, u1, .2f);
            float[] oa1 = vertex(x + outer * ca, y + outer * sa, top, ca, sa, 0, 1, u0, .2f);
            mesh.clipped(FRAME, hex, oa0, ob0, ob1);
            mesh.clipped(FRAME, hex, oa0, ob1, oa1);
            float[] ta = vertex(x + outer * ca, y + outer * sa, top, 0, 0, 1, 1, u0, 0);
            float[] tb = vertex(x + outer * cb, y + outer * sb, top, 0, 0, 1, 1, u1, 0);
            float[] tc = vertex(x + inner * cb, y + inner * sb, top, 0, 0, 1, 1, u1, .2f);
            float[] td = vertex(x + inner * ca, y + inner * sa, top, 0, 0, 1, 1, u0, .2f);
            mesh.clipped(FRAME, hex, ta, tb, tc);
            mesh.clipped(FRAME, hex, ta, tc, td);
            // Its inner face, seen through the glass, but at the farthest level.
            if (lod == LODS - 1) { continue; }
            float[] ia0 = vertex(x + inner * ca, y + inner * sa, bottom, -ca, -sa, 0, .8f, u0, 0);
            float[] ib0 = vertex(x + inner * cb, y + inner * sb, bottom, -cb, -sb, 0, .8f, u1, 0);
            float[] ib1 = vertex(x + inner * cb, y + inner * sb, top, -cb, -sb, 0, 1, u1, .2f);
            float[] ia1 = vertex(x + inner * ca, y + inner * sa, top, -ca, -sa, 0, 1, u0, .2f);
            mesh.clipped(FRAME, hex, ib0, ia0, ia1);
            mesh.clipped(FRAME, hex, ib0, ia1, ib1);
        }
    }

    /** A dome's floor: just below its glass, where the sun reaches it. */
    private static float floor(Dome dome) { return Math.max(dome.foot() + .4f, dome.ring() - 6); }

    /** A dome's floor inside its ring: paved, its plots a step above the streets. */
    private static void floor(GeneratedMesh mesh, List<float[]> hex, Design design, Dome dome) {
        float radius = dome.radius() - 1.4f, z = floor(dome);
        sector(mesh, hex, dome, PAVING, design == Design.BIODOME ? new float[] { .66f, .84f, .72f } : new float[] { .8f, .9f, .92f }, z, 0, radius, 0, 2 * Math.PI, 0);
        for (Plot plot : plots(design, dome)) {
            switch (plot.use()) {
                case LAWN, WATER -> plot(mesh, hex, dome, plot, LAWN, new float[] { 2, 3.3f, 1.2f }, z);
                case FARM -> {
                    // A park's beds stand on turf, a colony's on earth.
                    if (design == Design.BIODOME) { plot(mesh, hex, dome, plot, LAWN, new float[] { 1.7f, 2.4f, 1.3f }, z); }
                    else { plot(mesh, hex, dome, plot, PLINTH_MATERIAL, new float[] { .72f, .57f, .36f }, z); }
                }
                case HOMES, WORKS -> plot(mesh, hex, dome, plot, DECK, new float[] { 1.6f, 1.6f, 1.55f }, z);
            }
            if (plot.use() == Use.WATER) {
                pond(mesh, hex, dome, plot, PLINTH_MATERIAL, new float[] { 1.25f, 1.15f, .95f }, z + .45f, 1.16f);
                pond(mesh, hex, dome, plot, WATER, new float[] { .75f, 1.3f, 1.3f }, z + .6f, 1);
            }
        }
    }

    private static void pond(GeneratedMesh mesh, List<float[]> hex, Dome dome, Plot plot, String material, float[] colour, float z, float size) {
        float[] middle = null, before = null;
        for (int step = 0; step <= 36; step++) {
            double turn = Math.PI / 18 * step;
            float reach = plot.pond(turn) * size, x = plot.pondX() + reach * (float) Math.cos(turn), y = plot.pondY() + reach * (float) Math.sin(turn);
            float[] at = paved(dome, x, y, z, colour);
            if (middle == null) { middle = paved(dome, plot.pondX(), plot.pondY(), z, colour); }
            else { mesh.clipped(material, hex, middle, before, at); }
            before = at;
        }
    }

    private static void plot(GeneratedMesh mesh, List<float[]> hex, Dome dome, Plot plot, String material, float[] colour, float floor) {
        sector(mesh, hex, dome, material, colour, floor + .3f, plot.inner(), plot.outer(), plot.from(), plot.to(), plot.verge());
    }

    /** A flat ring sector about a dome's centre, its sides {@code verge} inside the angles' lines, cut to the hex. */
    private static void sector(GeneratedMesh mesh, List<float[]> hex, Dome dome, String material, float[] colour, float z, float inner,
          float outer, double from, double to, float verge) {
        double low = inner > 0 ? Math.asin(Math.min(1, verge / inner)) : 0, high = Math.asin(Math.min(1, verge / outer));
        int steps = Math.max(1, (int) Math.ceil((to - from) / Math.toRadians(8)));
        float[][] before = null;
        for (int step = 0; step <= steps; step++) {
            double share = (double) step / steps;
            // A narrow plot's inner sides meet before its inner edge: it ends in a point.
            double a = low * 2 >= to - from ? (from + to) / 2 : from + low + (to - from - 2 * low) * share;
            double b = from + high + (to - from - 2 * high) * share;
            float start = low * 2 >= to - from && inner > 0 ? (float) Math.max(inner, verge / Math.sin((to - from) / 2)) : inner;
            float[][] at = { paved(dome, start, a, z, colour), paved(dome, outer, b, z, colour) };
            if (before != null) {
                mesh.clipped(material, hex, before[0], before[1], at[1]);
                if (start > 0) { mesh.clipped(material, hex, before[0], at[1], at[0]); }
            }
            before = at;
        }
    }

    private static float[] paved(Dome dome, float from, double angle, float z, float[] colour) {
        return paved(dome, from * (float) Math.cos(angle), from * (float) Math.sin(angle), z, colour);
    }

    private static float[] paved(Dome dome, float x, float y, float z, float[] colour) {
        return new float[] { dome.x() + x, dome.y() + y, z, 0, 0, 1, colour[0], colour[1], colour[2], 1, x / 24, y / 24 };
    }

    /** A vertex in RigidGlb's layout: position, normal, colour (grey shade, opaque), UV. */
    private static float[] vertex(float x, float y, float z, float nx, float ny, float nz, float shade, float u, float v) {
        return new float[] { x, y, z, nx, ny, nz, shade, shade, shade, 1, u, v };
    }

    /** The upper half of a vertex-up icosphere on the unit sphere: points, outward faces and their unique edges. */
    record Geodesic(List<Vector3> points, List<int[]> faces, List<int[]> edges) {
        private static final Map<Integer, Geodesic> CACHE = new java.util.concurrent.ConcurrentHashMap<>();

        static Geodesic hemisphere(int frequency) {
            if (frequency < 2 || frequency % 2 != 0) { throw new IllegalArgumentException("Frequency must be even: " + frequency); }
            return CACHE.computeIfAbsent(frequency, Geodesic::build);
        }

        private static Geodesic build(int frequency) {
            List<Vector3> corners = new ArrayList<>();
            corners.add(new Vector3(0, 0, 1));
            double ringZ = 1 / Math.sqrt(5), ringRadius = 2 / Math.sqrt(5);
            for (int i = 0; i < 5; i++) {
                double upper = Math.toRadians(72 * i), lower = Math.toRadians(72 * i + 36);
                corners.add(new Vector3((float) (ringRadius * Math.cos(upper)), (float) (ringRadius * Math.sin(upper)), (float) ringZ));
                corners.add(new Vector3((float) (ringRadius * Math.cos(lower)), (float) (ringRadius * Math.sin(lower)), (float) -ringZ));
            }
            List<int[]> base = new ArrayList<>();
            for (int i = 0; i < 5; i++) {
                int upper = 1 + 2 * i, lower = 2 + 2 * i, nextUpper = 1 + 2 * ((i + 1) % 5), nextLower = 2 + 2 * ((i + 1) % 5);
                base.add(new int[] { 0, upper, nextUpper });
                base.add(new int[] { upper, lower, nextUpper });
                base.add(new int[] { nextUpper, lower, nextLower });
            }
            List<Vector3> points = new ArrayList<>();
            Map<List<Integer>, Integer> index = new HashMap<>();
            List<int[]> faces = new ArrayList<>();
            for (int[] triangle : base) {
                Vector3 a = corners.get(triangle[0]), b = corners.get(triangle[1]), c = corners.get(triangle[2]);
                int[][] grid = new int[frequency + 1][];
                for (int i = 0; i <= frequency; i++) {
                    grid[i] = new int[frequency + 1 - i];
                    for (int j = 0; j <= frequency - i; j++) {
                        Vector3 point = new Vector3(a).scl(1 - (float) (i + j) / frequency)
                              .mulAdd(b, (float) i / frequency).mulAdd(c, (float) j / frequency).nor();
                        if (Math.abs(point.z) < 1e-5f) { point.z = 0; point.nor(); }
                        var key = List.of(Math.round(point.x * 1e5f), Math.round(point.y * 1e5f), Math.round(point.z * 1e5f));
                        grid[i][j] = index.computeIfAbsent(key, ignored -> {
                            points.add(point);
                            return points.size() - 1;
                        });
                    }
                }
                for (int i = 0; i < frequency; i++) {
                    for (int j = 0; j < frequency - i; j++) {
                        add(faces, points, grid[i][j], grid[i + 1][j], grid[i][j + 1]);
                        if (j < frequency - i - 1) { add(faces, points, grid[i + 1][j], grid[i + 1][j + 1], grid[i][j + 1]); }
                    }
                }
            }
            Set<List<Integer>> seen = new java.util.HashSet<>();
            List<int[]> edges = new ArrayList<>();
            for (int[] face : faces) {
                for (int k = 0; k < 3; k++) {
                    int p = face[k], q = face[(k + 1) % 3];
                    if (seen.add(List.of(Math.min(p, q), Math.max(p, q)))) { edges.add(new int[] { p, q }); }
                }
            }
            return new Geodesic(List.copyOf(points), List.copyOf(faces), List.copyOf(edges));
        }

        /** Keeps a face of the upper half, wound to face outward. */
        private static void add(List<int[]> faces, List<Vector3> points, int a, int b, int c) {
            Vector3 pa = points.get(a), pb = points.get(b), pc = points.get(c);
            if (pa.z + pb.z + pc.z < -1e-4f) { return; }
            Vector3 normal = new Vector3(pb).sub(pa).crs(new Vector3(pc).sub(pa));
            faces.add(normal.dot(new Vector3(pa).add(pb).add(pc)) < 0 ? new int[] { a, c, b } : new int[] { a, b, c });
        }
    }
}
