/* Copyright (C) 2026 The MegaMek Team. SPDX-License-Identifier: GPL-3.0-or-later */
package megamek.client.ui.clientGUI.boardview.gpu;

import static megamek.client.ui.clientGUI.boardview.gpu.BoardRelief.lerp;
import static megamek.client.ui.clientGUI.boardview.gpu.BoardRelief.smooth;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.megamek.render.math.Vector3;

/**
 * One hex of the {@link BoardLandform}: six triangles from the centre to the hex's sides, whose edges are halved until
 * they follow the ground. An edge decides from its own two ends whether it is halved, so the triangles on both sides of
 * it agree, and so do two hexes, at any detail, about the side between them.
 */
final class BoardLandformMesh {
    /**
     * One side of the hex, counter-clockwise. {@code points}: its fitted places in order, or just its ends where the
     * landform crosses it, {@code free}; an end without a height, NaN, is the landform's too. {@code first} and
     * {@code last}: the corner's fitted line from where this hex's ground reaches the corner down to this side, both
     * included, null where there is none. {@code step}: how long an edge along a free side may be on a slope, in metres.
     */
    record Side(List<Vector3> points, boolean free, List<Vector3> first, List<Vector3> last, float step) { }

    /** A sample of the ground: its place, in world units, and what the landform found there. */
    static final class Point {
        final Vector3 place = new Vector3(), normal = new Vector3();
        /** How far the fitted points nearby take the ground from the landform. */
        private final Vector3 lift = new Vector3();
        private float u, v, busy;
        private boolean border, fitted;
        /** The length of the longest single step between fitted points here: edges beside it need not be shorter. */
        private float room;
        float foot, rim, high, cliff, rock, wall, light;
        /** The vertices this point has become, as level ground and as slope, and the normals of the faces of each. */
        Vector3 ground, slope;
        final Vector3 level = new Vector3(), steep = new Vector3();

        /** The normal as level ground or as slope: a rock face stands at an angle on the ground, a bank rolls out into it. */
        Vector3 normal(boolean slope) {
            Vector3 own = slope ? steep : level;
            float share = border ? 0 : smooth((rock - .3f) / .4f);
            return share <= 0 || own.isZero() ? normal : new Vector3(normal).lerp(new Vector3(own).nor(), share).nor();
        }
    }

    /** A face of the ground, counter-clockwise, and whether it is a slope. */
    record Triangle(Point a, Point b, Point c, boolean slope) {
        /**
         * Level ground and slopes take their covers from different fields. The level ground's runs over every gentle
         * slope, so that the two meet on the steep part of a bank, where the ground breaks open. A cliff keeps the
         * slope's from its foot to its rim, its ledges and its scree too. {@code level}: how level the face itself lies,
         * from 0 to 1. A level one beside a wall shares corners with it, normals and all, and an upright one with level ground.
         */
        static boolean slope(Point a, Point b, Point c, float level) {
            return a.normal.z + b.normal.z + c.normal.z < 3 * .88f && level < .99f || level < .5f || a.wall + b.wall + c.wall > 1.8f
                  || Math.min(a.rock, Math.min(b.rock, c.rock)) > .5f;
        }
    }

    /** A line between two samples, halved on demand. */
    private static final class Edge {
        private final Point a, b;
        /** How long it may be on a slope; 0 where its halves are given. */
        private final float step;
        private final boolean border;
        /** How many halvings led to it. */
        private final int depth;
        private Point middle;
        private Edge first, second;

        Edge(Point a, Point b, float step, boolean border, int depth) {
            this.a = a;
            this.b = b;
            this.step = step;
            this.border = border;
            this.depth = depth;
        }

        Edge half(Point end) { return end == a ? first : second; }
    }

    /** The most halvings of a line. */
    private static final int DEEPEST = 7;

    private final BoardLandform land;
    private final BoardLandform.Spot spot = new BoardLandform.Spot();
    private final float m = BoardRelief.metres(1), step;
    private final Edge[] rims = new Edge[6];
    /** The free sides, each from corner to corner as the hex across it has it too. */
    private final List<Edge> shared = new ArrayList<>();
    private final List<Point[]> faces = new ArrayList<>();
    final List<Triangle> triangles = new ArrayList<>();
    /** The ground round the centre that carries trees and stones, short of cliffs, and where each side starts in it. */
    final List<Vector3> clear = new ArrayList<>();
    final int[] clearStarts = new int[7];

    /** {@code step}: how long an edge may be on a slope, in metres; {@code sides} from the first corner on. */
    BoardLandformMesh(BoardLandform land, Vector3 centre, Side[] sides, float step) {
        this.land = land;
        this.step = step;
        Point middle = fitted(centre);
        middle.border = false;
        Point[] corners = new Point[6];
        for (int e = 0; e < 6; e++) {
            corners[e] = fitted(sides[e].first() == null ? sides[e].points().getFirst() : sides[e].first().getFirst());
            if (sides[e].free() && sides[e].first() == null) { normal(corners[e], null); }
        }
        Edge[] spokes = new Edge[6];
        for (int e = 0; e < 6; e++) { spokes[e] = new Edge(middle, corners[e], step, false, 0); }
        for (int e = 0; e < 6; e++) {
            Point from = corners[e], to = corners[(e + 1) % 6];
            rims[e] = rim(middle, sides[e], from, to);
            fill(middle, from, to, spokes[e], rims[e], spokes[(e + 1) % 6]);
        }
        unfold();
        light();
        footing(middle, corners);
    }

    /** The ground's places along side e, from corner to corner. */
    List<Vector3> places(int e) {
        List<Point> side = new ArrayList<>(List.of(rims[e].a));
        points(rims[e], side);
        return side.stream().map(p -> p.place).toList();
    }

    private static void points(Edge edge, List<Point> points) {
        if (edge.middle == null) {
            points.add(edge.b);
        } else {
            points(edge.first, points);
            points(edge.second, points);
        }
    }

    /** A side of the hex from corner to corner; where a line leads down to it at an end, the side takes it in. */
    private Edge rim(Point centre, Side side, Point from, Point to) {
        List<Edge> parts = new ArrayList<>();
        Point start = side.first() == null ? from : line(centre, from, side.first(), true, parts);
        List<Edge> rise = new ArrayList<>();
        Point end = side.last() == null ? to : line(centre, to, side.last(), false, rise);
        if (side.free()) {
            Edge whole = new Edge(start, end, side.step(), true, 0);
            if (side.first() != null) { normal(start, whole); }
            if (side.last() != null) { normal(end, whole); }
            pieces(whole, parts);
            // Fitted walls can pull both corners of a side together.
            if (start.u != end.u || start.v != end.v) { shared.add(whole); }
        } else {
            Point previous = start;
            for (int i = 1; i < side.points().size(); i++) {
                Point next = i == side.points().size() - 1 ? end : fitted(side.points().get(i));
                parts.add(single(previous, next));
                previous = next;
            }
        }
        parts.addAll(rise);
        return join(parts, 0, parts.size());
    }

    /**
     * Adds a corner's line to a side, from its top down at the side's start and from its low end up at the side's end.
     * Where it turns back under the side beside it, the ground falls straight from the top instead.
     */
    private Point line(Point centre, Point top, List<Vector3> places, boolean first, List<Edge> parts) {
        List<Point> line = new ArrayList<>(List.of(top));
        for (Vector3 place : places.subList(1, places.size())) {
            Point p = fitted(place);
            p.border = false;
            line.add(p);
        }
        int end = line.size() - 1, i = end;
        while (i > 0 && !behind(centre, top, line.get(i), first)) { i--; }
        i = Math.min(end, i + 1);
        List<Edge> steps = new ArrayList<>();
        Edge near = i > 1 ? between(top, line.get(i), step, first) : single(line, 1, first);
        steps.add(near);
        for (int j = i; j > 1; j--) {
            Edge next = j == 2 ? single(line, 1, first) : between(top, line.get(j - 1), 0, first), side = single(line, j, first);
            if (first) { fill(top, line.get(j - 1), line.get(j), next, side, near); } else { fill(line.get(j), line.get(j - 1), top, side, next, near); }
            near = next;
        }
        for (int j = i + 1; j <= end; j++) { steps.add(single(line, j, first)); }
        parts.addAll(first ? steps : steps.reversed());
        return line.getLast();
    }

    /** Whether p lies past the top of its line, seen from the centre: under the ground of the side beside it. */
    private static boolean behind(Point centre, Point top, Point p, boolean first) {
        float x = top.place.x - centre.place.x, y = top.place.y - centre.place.y;
        float past = (x * (p.place.y - centre.place.y) - y * (p.place.x - centre.place.x)) / (float) Math.hypot(x, y);
        return (first ? -past : past) > BoardRelief.metres(.3f);
    }

    private static Edge between(Point top, Point low, float step, boolean first) {
        return new Edge(first ? top : low, first ? low : top, step, false, 0);
    }

    /** The step of a corner's line down to its place {@code j}. */
    private static Edge single(List<Point> line, int j, boolean first) {
        return single(line.get(first ? j - 1 : j), line.get(first ? j : j - 1));
    }

    /** The parts of a free side, close to a fitted end as short as its halves get there. */
    private void pieces(Edge edge, List<Edge> parts) {
        if ((edge.a.fitted || edge.b.fitted) && halved(edge)) {
            pieces(edge.first, parts);
            pieces(edge.second, parts);
        } else {
            parts.add(edge);
        }
    }

    /** A single step between two fitted points. */
    private static Edge single(Point a, Point b) {
        float length = a.place.dst(b.place) / BoardRelief.metres(1);
        a.room = Math.max(a.room, length);
        b.room = Math.max(b.room, length);
        return new Edge(a, b, 0, true, 0);
    }

    /** The parts from {@code from} to {@code to} as one edge, halved where half of their length lies on either side. */
    private static Edge join(List<Edge> parts, int from, int to) {
        if (to - from == 1) { return parts.get(from); }
        float total = 0, length = 0;
        for (Edge part : parts.subList(from, to)) { total += part.a.place.dst(part.b.place); }
        int half = from;
        do {
            Edge part = parts.get(half++);
            length += part.a.place.dst(part.b.place);
        } while (half < to - 1 && length + parts.get(half).a.place.dst(parts.get(half).b.place) / 2 < total / 2);
        Edge first = join(parts, from, half), second = join(parts, half, to);
        Edge whole = new Edge(first.a, second.b, 0, true, 0);
        whole.first = first;
        whole.second = second;
        whole.middle = first.b;
        return whole;
    }

    private Point fitted(Vector3 place) {
        Point p = point(place.x / m, place.y / m);
        if (!Float.isNaN(place.z)) {
            p.lift.set(place).sub(p.place);
            p.place.set(place);
            p.fitted = true;
        }
        // A wall of rock that stands just here is lit by its own faces, and the level ground at its rim by its own.
        if (far(p)) { p.rock = 1; } else { p.border = true; }
        return p;
    }

    /** Whether a fitted point lies metres above or below the landform, at the rim or the foot of a wall that stands right there. */
    private boolean far(Point p) { return p.lift.len() > 2.5f * m; }

    /**
     * What a point's lift takes along of the ground beside it. That of a wall says nothing of the ground a step aside:
     * half of it would hollow out a road that runs along the rim.
     */
    private Vector3 passed(Point p) { return far(p) ? new Vector3() : p.lift; }

    /** The landform's own sample at a point, in metres. */
    private Point point(float u, float v) {
        land.at(u, v, spot);
        Point p = new Point();
        p.u = u;
        p.v = v;
        p.place.set(spot.x * m, spot.y * m, spot.z * m);
        p.foot = spot.foot;
        p.rim = spot.rim;
        p.high = spot.high;
        p.cliff = spot.cliff;
        p.rock = spot.rock;
        p.wall = spot.wall;
        p.light = spot.light;
        p.busy = spot.busy;
        return p;
    }

    /** Whether an edge has halves: given ones, or where it is too long for the ground between its ends. */
    private boolean halved(Edge edge) {
        if (edge.middle != null || edge.step == 0) { return edge.middle != null; }
        if (edge.depth >= DEEPEST) { return false; }
        Point a = edge.a, b = edge.b;
        float length = a.place.dst(b.place) / m;
        float room = edge.border ? 0 : Math.max(a.room, b.room);
        float busy = (a.busy + b.busy) / 2, longest = edge.step * (busy < 1 ? 2 - busy : Math.max(.5f, 1.5f - .5f * busy));
        if (length <= Math.max(room, longest)) { return false; }
        Point p = point((a.u + b.u) / 2, (a.v + b.v) / 2);
        // A slope may run between two level ends. Without one the ground needs few samples, a fitted end a near one.
        if (length <= 4 * edge.step && a.busy + b.busy + p.busy == 0 && !(edge.border && (a.fitted || b.fitted))) { return false; }
        // The fitted ground lets go within half a side.
        if ((a.u - b.u) * (a.u - b.u) + (a.v - b.v) * (a.v - b.v) < 100) { p.lift.set(passed(a)).add(passed(b)).scl(.5f); }
        // On a cliff they lie metres apart; there the point stays between the heights that it has and its ends have.
        float z = p.place.z, low = Math.min(z, Math.min(a.place.z, b.place.z)), high = Math.max(z, Math.max(a.place.z, b.place.z));
        p.lift.z = Math.clamp(z + p.lift.z, low, high) - z;
        p.place.add(p.lift);
        if (edge.border) {
            p.border = true;
            normal(p, edge);
        }
        edge.middle = p;
        edge.first = new Edge(a, p, edge.step, edge.border, edge.depth + 1);
        edge.second = new Edge(p, b, edge.step, edge.border, edge.depth + 1);
        return true;
    }

    /** The triangle a, b, c, counter-clockwise, and the edges after each. */
    private void fill(Point a, Point b, Point c, Edge ab, Edge bc, Edge ca) {
        boolean first = halved(ab), second = halved(bc), third = halved(ca);
        int depth = 1 + Math.max(ab.depth, Math.max(bc.depth, ca.depth));
        // Turned until the halved edges come first.
        if (first && third && !second) {
            fill(c, a, b, ca, ab, bc);
        } else if (!first && second) {
            fill(b, c, a, bc, ca, ab);
        } else if (!first && third) {
            fill(c, a, b, ca, ab, bc);
        } else if (!first) {
            faces.add(new Point[] { a, b, c });
        } else if (!second) {
            Point p = ab.middle;
            Edge across = new Edge(p, c, step, false, depth);
            fill(a, p, c, ab.half(a), across, ca);
            fill(p, b, c, ab.half(b), bc, across);
        } else if (!third) {
            Point p = ab.middle, q = bc.middle;
            Edge near = new Edge(p, q, step, false, depth);
            fill(p, b, q, ab.half(b), bc.half(b), near);
            if (a.place.dst2(q.place) < p.place.dst2(c.place)) {
                Edge across = new Edge(a, q, step, false, depth);
                fill(a, p, q, ab.half(a), near, across);
                fill(a, q, c, across, bc.half(c), ca);
            } else {
                Edge across = new Edge(p, c, step, false, depth);
                fill(a, p, c, ab.half(a), across, ca);
                fill(p, q, c, near, bc.half(c), across);
            }
        } else {
            Point p = ab.middle, q = bc.middle, r = ca.middle;
            Edge pq = new Edge(p, q, step, false, depth), qr = new Edge(q, r, step, false, depth), rp = new Edge(r, p, step, false, depth);
            fill(a, p, r, ab.half(a), rp, ca.half(a));
            fill(p, b, q, ab.half(b), bc.half(b), pq);
            fill(r, q, c, qr, bc.half(c), ca.half(c));
            fill(p, q, r, pq, qr, rp);
        }
    }

    /** The normal both hexes give a point of the side between them: from the landform itself, not from either's mesh. */
    private void normal(Point p, Edge side) {
        float d = .5f;
        Vector3 here = new Vector3(p.place).sub(p.lift), east = point(p.u + d, p.v).place.sub(here), north = point(p.u, p.v + d).place.sub(here);
        float x = side == null ? 0 : side.b.u - side.a.u, y = side == null ? 0 : side.b.v - side.a.v;
        // The ground also follows the lift along the side, if it has any length.
        if (x != 0 || y != 0) {
            float scale = d / (x * x + y * y);
            Vector3 lift = new Vector3(passed(side.b)).sub(passed(side.a));
            east.mulAdd(lift, x * scale);
            north.mulAdd(lift, y * scale);
        }
        p.normal.set(east).crs(north).nor();
        if (p.normal.z < 0) { p.normal.scl(-1); }
    }

    /**
     * Where rock stands out to different sides within a step the ground may fold: a face then looks the other way than
     * the same face with its rock left flat, which an overhang never does. There it stands out as far as beside it.
     */
    private void unfold() {
        for (Edge whole : shared) {
            List<Point> side = new ArrayList<>(List.of(whole.a));
            points(whole, side);
            // Each round looks at the last one's places only, and little by little: both hexes at a side come to one result.
            for (int round = 0; round < 8; round++) {
                List<Vector3> places = side.stream().map(p -> new Vector3(p.place)).toList();
                for (int i = 1; i < side.size() - 1; i++) {
                    float share = Math.max(folded(side, places, i - 1), folded(side, places, i)) / 2;
                    if (share == 0) { continue; }
                    Vector3 flat = flat(side.get(i)), beside = new Vector3(places.get(i - 1)).sub(flat(side.get(i - 1)))
                          .add(new Vector3(places.get(i + 1)).sub(flat(side.get(i + 1))));
                    side.get(i).place.x = lerp(places.get(i).x, flat.x + beside.x / 2, share);
                    side.get(i).place.y = lerp(places.get(i).y, flat.y + beside.y / 2, share);
                }
            }
        }
        boolean folded = true;
        for (int round = 0; round < 30 && folded; round++) {
            folded = false;
            for (Point[] t : faces) {
                if (!folded(t[0], t[1], t[2])) { continue; }
                folded = true;
                Vector3 a = flat(t[0]), b = flat(t[1]), c = flat(t[2]);
                float x = (t[0].place.x - a.x + t[1].place.x - b.x + t[2].place.x - c.x) / 3;
                float y = (t[0].place.y - a.y + t[1].place.y - b.y + t[2].place.y - c.y) / 3;
                for (Point p : t) {
                    if (p.border || p.fitted) { continue; }
                    Vector3 flat = flat(p);
                    p.place.x = (p.place.x + flat.x + x) / 2;
                    p.place.y = (p.place.y + flat.y + y) / 2;
                }
            }
        }
    }

    /** How far the step after a side's point i is from leading along the side: 0 from a third of the way on, 1 where it turns back. */
    private float folded(List<Point> side, List<Vector3> places, int i) {
        Point a = side.get(i), b = side.get(i + 1);
        Vector3 from = places.get(i), to = places.get(i + 1);
        float x = b.u - a.u, y = b.v - a.v;
        return Math.clamp(1 - 3 * ((to.x - from.x) * x + (to.y - from.y) * y) / ((x * x + y * y) * m), 0, 1);
    }

    /** Whether a triangle looks the other way than without its rock, or hangs over so far that it could reach others below. */
    private boolean folded(Point a, Point b, Point c) {
        float ux = b.place.x - a.place.x, uy = b.place.y - a.place.y, uz = b.place.z - a.place.z;
        float vx = c.place.x - a.place.x, vy = c.place.y - a.place.y, vz = c.place.z - a.place.z;
        float px = flatX(b) - flatX(a), py = flatY(b) - flatY(a), qx = flatX(c) - flatX(a), qy = flatY(c) - flatY(a);
        float x = uy * vz - uz * vy, y = uz * vx - ux * vz, z = ux * vy - uy * vx;
        return z < 0 && z * z > .1f * (x * x + y * y) || x * (py * vz - uz * qy) + y * (uz * qx - px * vz) + z * (px * qy - py * qx) < 0;
    }

    /** A point's place without the rock that stands out there. */
    private Vector3 flat(Point p) { return new Vector3(flatX(p), flatY(p), p.place.z); }

    private float flatX(Point p) { return p.fitted ? p.place.x : p.u * m + p.lift.x; }

    private float flatY(Point p) { return p.fitted ? p.place.y : p.v * m + p.lift.y; }

    /** Normals within the hex follow its mesh; its border keeps the ones it shares. */
    private void light() {
        for (Point[] t : faces) {
            Vector3 face = face(t[0].place, t[1].place, t[2].place);
            for (Point p : t) { if (!p.border) { p.normal.add(face); } }
        }
        for (Point[] t : faces) {
            for (Point p : t) { if (p.normal.isZero()) { p.normal.set(0, 0, 1); } else if (!p.border) { p.normal.nor(); } }
        }
        // Nothing loose holds on so steep a part of a cliff: it is bare rock.
        for (Point[] t : faces) { for (Point p : t) { if (p.cliff > 0) { p.rock = Math.max(p.rock, smooth((.66f - p.normal.z) / .16f)); } } }
        for (Point[] t : faces) {
            Vector3 face = face(t[0].place, t[1].place, t[2].place);
            boolean slope = Triangle.slope(t[0], t[1], t[2], face.z / face.len());
            for (Point p : t) { (slope ? p.steep : p.level).add(face); }
            triangles.add(new Triangle(t[0], t[1], t[2], slope));
        }
    }

    /** The normal of a triangle, as long as twice its area. */
    private static Vector3 face(Vector3 a, Vector3 b, Vector3 c) {
        return new Vector3(b).sub(a).crs(new Vector3(c).sub(a));
    }

    /** Traces the ground that carries trees and stones: out to the first steep triangle in each direction. */
    private void footing(Point centre, Point[] corners) {
        int parts = 4;
        float[] reach = new float[6 * parts];
        Arrays.fill(reach, 1);
        float apothem = BoardGeometry.height() / 2;
        // The directions the ground is traced in.
        Vector3[] ways = new Vector3[reach.length];
        for (int i = 0; i < ways.length; i++) {
            ways[i] = end(corners, i, parts).sub(centre.place);
            ways[i].z = 0;
            ways[i].nor();
        }
        for (Point[] t : faces) {
            if (face(t[0].place, t[1].place, t[2].place).nor().z > .8f) { continue; }
            for (Point p : t) {
                float x = p.place.x - centre.place.x, y = p.place.y - centre.place.y, near = .97f * (float) Math.sqrt(x * x + y * y);
                // The hex's own measure: 1 on its sides.
                float out = Math.max(Math.abs(y), .8660254f * Math.abs(x) + .5f * Math.abs(y)) / apothem;
                for (int i = 0; i < reach.length; i++) {
                    if (x * ways[i].x + y * ways[i].y > near) { reach[i] = Math.min(reach[i], Math.max(.3f, out - .06f)); }
                }
            }
        }
        for (int i = 0; i < reach.length; i++) {
            if (i % parts == 0) { clearStarts[i / parts] = i; }
            Vector3 end = end(corners, i, parts);
            clear.add(new Vector3(lerp(centre.place.x, end.x, reach[i]), lerp(centre.place.y, end.y, reach[i]), centre.place.z));
        }
        clearStarts[6] = reach.length;
    }

    private static Vector3 end(Point[] corners, int i, int parts) {
        return new Vector3(corners[i / parts].place).lerp(corners[(i / parts + 1) % 6].place, i % parts / (float) parts);
    }
}
