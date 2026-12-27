/* Copyright (C) 2026 The MegaMek Team. SPDX-License-Identifier: GPL-3.0-or-later */
package megamek.client.ui.clientGUI.boardview.gpu;

import static megamek.client.ui.clientGUI.boardview.gpu.BoardRelief.gradient;
import static megamek.client.ui.clientGUI.boardview.gpu.BoardRelief.lerp;
import static megamek.client.ui.clientGUI.boardview.gpu.BoardRelief.smooth;
import static megamek.client.ui.clientGUI.boardview.gpu.BoardRelief.smoothMin;

import java.util.ArrayList;
import java.util.List;

import org.megamek.render.math.Vector3;

/**
 * The free-form ground of {@link BoardRelief.StepOutline#REALISTIC}: one surface over the whole board, whichever hex
 * asks. It passes through every hex centre at the hex's level and runs between them as country does. Each level has its
 * own contour, drawn where a kernel over the hexes at or above it falls to one half and then bent by the wind and the
 * water; every hex keeps a calm patch round its centre. Contours that keep apart make banks and hillsides; where three
 * or more run together the ground breaks into a cliff over its scree. All lengths here are metres.
 */
final class BoardLandform {
    /**
     * A hex as the landform sees it: the centre, the level and the ground of it. {@code free} ground is the landform's
     * own; the rest is fitted (water, paving, roads, buildings) and only draws the higher ground beside it down to its
     * edge, a water hex {@code depth} levels deep. {@code cliffs}: the middles of the edges an author made cliffs of, as
     * x and y in turn. {@code way}: the course of the hex's road, which the slopes keep clear of, as pieces of x, y and
     * the road's level at one end and the other.
     * A place off the board has the level {@link #NONE}: the ground runs on to the board's edge and is cut there.
     */
    record Hex(float x, float y, int level, int depth, int family, boolean free, float[] cliffs, float[] way) { }

    static final int NONE = Integer.MAX_VALUE;

    /**
     * The line down a corner in which the bank or wall of fitted ground ends beside free ground: its places from rim to
     * foot and the way down, across the corner.
     */
    record End(List<Vector3> line, float downX, float downY) {
        Vector3 rim() { return line.getFirst(); }

        Vector3 foot() { return line.getLast(); }

        /** The line's height as far down the slope as a point lies; a little beside it an even slope, whatever the line's own shape. */
        float height(float x, float y) {
            float sought = along(x, y), even = lerp(rim().z, foot().z, Math.clamp(sought / Math.max(1, along(foot().x, foot().y)), 0, 1));
            return lerp(own(sought), even, smooth(BoardRelief.distance(x, y, rim().x, rim().y, foot().x, foot().y)));
        }

        private float own(float sought) {
            float before = 0;
            for (int i = 1; i < line.size(); i++) {
                Vector3 a = line.get(i - 1), b = line.get(i);
                // An overhang counts as upright.
                float next = Math.max(before + .05f, along(b.x, b.y));
                if (sought < next) { return sought <= before ? a.z : lerp(a.z, b.z, (sought - before) / (next - before)); }
                before = next;
            }
            return foot().z;
        }

        private float along(float x, float y) { return (x - rim().x) * downX + (y - rim().y) * downY; }
    }

    /**
     * How a ground weathers. {@code spur}: how far the wind and the water bend its contours, {@code gully} the depth of
     * the furrows down its slopes, {@code width} half the run of a one-level slope, {@code crag} the levels in one step
     * from which it breaks into rock, {@code scree} the share of a cliff its debris buries. Level ground swells by
     * {@code roll}, lies in dunes {@code dune} high and is struck by {@code pits} impacts for each place of one. The
     * rock itself has the shape of its ground's cliffs in the other outlines.
     */
    private record Form(float spur, float gully, float width, float crag, float scree, float roll, float dune, float pits) { }

    private static final Form MEADOW = new Form(8, .8f, 7.6f, 2.05f, .24f, .7f, 0, 0);
    /** Indexed by {@link BoardScene.Surface#ordinal()}. */
    private static final Form[] FORMS = {
          MEADOW,
          // DIRT: washed into gullies.
          new Form(7, 1.7f, 7.2f, 1.9f, .28f, .6f, 0, 0),
          // SAND: long, smooth dunes over sandstone.
          new Form(9, .3f, 8.2f, 2.2f, .3f, .8f, 1.7f, 0),
          // ROCK: short, stony slopes.
          new Form(7, 1.6f, 6.6f, 1.15f, .22f, .7f, 0, 0),
          // CONCRETE keeps its fitted ground.
          MEADOW,
          // SNOW: drifts round every edge off.
          new Form(8, .6f, 7.8f, 2.1f, .28f, .8f, .7f, 0),
          // LUNAR: slumped, without running water.
          new Form(7, .5f, 7.6f, 2.1f, .3f, .7f, 0, 1),
          // FUNGUS
          new Form(8, .9f, 7.2f, 1.9f, .24f, .7f, 0, 0),
          // DESERT, MARS: mesas and washes.
          new Form(8, 1.8f, 6.8f, 1.1f, .3f, .7f, .3f, 0),
          new Form(8, 1.2f, 7, 1.15f, .32f, .7f, .5f, .16f),
          // VOLCANO: the lobes of old flows, broken sharply.
          new Form(8, 1.1f, 6.4f, 1.1f, .22f, .8f, 0, 0),
          MEADOW,
    };

    /** The ground over one point. Reused, as a hex asks for thousands. */
    static final class Spot {
        /** The place of the ground, its rock standing out or back from the point asked for. */
        float x, y, z;
        /**
         * How far the foot and the rim of the steps here lie: in the slope the height over the one and below the other,
         * before and behind it the way to them, 99 where none is near.
         */
        float foot, rim;
        /** The height of the steps here, and of the cliff that stands or falls off nearby, 0 without one. */
        float high, cliff;
        /** How much of a rock cliff the ground is, from 0 to 1, and the ground whose rock it shows. */
        float rock;
        int family;
        /** How high the ground stands in the face of a cliff, over its foot or below its rim, whichever is nearer. */
        float wall;
        /** Where the mesh needs its samples: 0 on level ground, 1 on a slope, 2 where its crest breaks off sharply. */
        float busy;
        /** The light that reaches the ground, from 0 to 1. */
        float light;
    }

    /** How far a hex's level is heard. The centre keeps a calm patch as wide as the hexes' distance leaves. */
    private static final float REACH = 23;
    /** Half the distance between two centres. */
    private static final float APOTHEM = 13;
    /** Most levels the ground may step through within one kernel; deeper steps are drawn as deep as this. */
    private static final int LAYERS = 64;
    /** How far before its face the debris of a cliff may reach. */
    private static final float TOE = 10.5f;
    /** How far behind its face a cliff's rim reaches full height. */
    private static final float CREST = 3.4f;
    /** From a road's middle to the middle of the nearest slope. */
    private static final float ROOM = 12;
    /** From a road's middle to the end of the ground it reserves, its shoulder and the widest bends and junctions included. */
    private static final float ROAD = 8;

    private final Hex[] all;
    /** The {@link #count} hexes near enough to the last point asked for to matter there. */
    private final Hex[] hexes = new Hex[19];
    private int count;
    private final float level = BoardGeometry.level() / BoardRelief.metres(1);
    private final float[] weights = new float[19], ways = new float[19], sides = new float[19], slopeX = new float[19], slopeY = new float[19];
    private final float[] contour = new float[LAYERS], sure = new float[LAYERS];
    /** By contour, how far the ground that the roads over and below it reserve lies, and how much room its slope has there. */
    private final float[] carried = new float[LAYERS], cleared = new float[LAYERS], room = new float[LAYERS];
    /** The height of the open ground's relief at each hex's centre, which the hex's own ground is to have as its level. */
    private final float[] datums = new float[19], datum = new float[19];
    /** How the last furrow's ground falls away across it. */
    private float turn;
    private float windX, windY;
    /** How far the roads run below and above the height last asked for (#along). */
    private float below, over;
    /** How much of the last cliff its debris buries, and how many metres of its face show above it (#cliff). */
    private float heap, wall;
    /** Where the last open ground needs samples (Spot#busy) and how much of the sky it sees. */
    private float broken, sky;

    private final End[] ends;
    private final float[] ties;
    /** The middles of the edges steep enough to break into cliffs, as x and y in turn. */
    private final float[] scarps;

    /**
     * {@code hexes}: a hex and the two rings round it, in the order of their coordinates; {@code ends}: where fitted
     * ground ends at the hex's corners.
     */
    BoardLandform(List<Hex> hexes, List<End> ends) {
        all = hexes.toArray(Hex[]::new);
        this.ends = ends.toArray(End[]::new);
        ties = new float[this.ends.length];
        for (int i = 0; i < all.length; i++) {
            Hex hex = all[i];
            if (hex.free()) { datums[i] = open(hex.x(), hex.y(), FORMS[hex.family()].roll(), FORMS[hex.family()].dune()); }
        }
        List<Float> middles = new ArrayList<>();
        for (Hex hex : all) {
            for (Hex below : all) {
                if (!hex.free() || below.level() == NONE || hex.level() - below.level() + below.depth() < FORMS[hex.family()].crag()
                      || length(hex.x() - below.x(), hex.y() - below.y()) > 2.2f * APOTHEM) { continue; }
                middles.add((hex.x() + below.x()) / 2);
                middles.add((hex.y() + below.y()) / 2);
            }
        }
        scarps = new float[middles.size()];
        for (int i = 0; i < scarps.length; i++) { scarps[i] = middles.get(i); }
    }

    /** Collects the hexes within {@code reach} metres of a point; whether free ground is among them. */
    private boolean near(float x, float y, float reach) {
        boolean free = false;
        count = 0;
        for (int i = 0; i < all.length; i++) {
            float dx = x - all[i].x(), dy = y - all[i].y();
            if (dx * dx + dy * dy > reach * reach) { continue; }
            free |= all[i].free();
            datum[count] = datums[i];
            hexes[count++] = all[i];
        }
        return free;
    }

    /** The distance to a contour, in metres, from the log odds of the kernel that draws it. */
    private static float metres(float odds) {
        float l = Math.clamp(odds, -4.5f, 4.5f);
        return 2.1f * l - .02f * l * l * l + (odds - l);
    }

    private static float bump(float t) {
        float x = 1 - t * t;
        return x <= 0 ? 0 : x * x;
    }

    private static float length(float x, float y) { return (float) Math.sqrt(x * x + y * y); }

    /** How far a point lies outside a hex's straight edges, negative within them. */
    private static float outside(Hex hex, float x, float y) {
        float dx = Math.abs(x - hex.x()), dy = Math.abs(y - hex.y()), side = 1.1547005f * APOTHEM;
        float over = Math.max(dy, .8660254f * dx + .5f * dy) - APOTHEM;
        if (over <= 0 || dx < side / 2 && dy > APOTHEM) { return over; }
        // Round the corners the distance is that to the corner.
        float along = .5f * (dx - side / 2) - .8660254f * (dy - APOTHEM);
        return along < 0 ? length(dx - side / 2, dy - APOTHEM) : along > side ? length(dx - side, dy) : over;
    }

    /** Brings {@link #below} and {@link #over} down to the distance of a hex's road, where it runs below and above a level. */
    private void along(Hex hex, float x, float y, float level) {
        float[] way = hex.way();
        for (int i = 0; i < way.length; i += 6) {
            float ax = way[i], ay = way[i + 1], bx = way[i + 3], by = way[i + 4], a = way[i + 2] - level, b = way[i + 5] - level;
            if (a > 0 != b > 0) {
                float t = a / (a - b), cx = lerp(ax, bx, t), cy = lerp(ay, by, t);
                float first = BoardRelief.distance(x, y, ax, ay, cx, cy), second = BoardRelief.distance(x, y, cx, cy, bx, by);
                below = Math.min(below, a > 0 ? second : first);
                over = Math.min(over, a > 0 ? first : second);
            } else {
                float whole = BoardRelief.distance(x, y, ax, ay, bx, by);
                if (a > 0) { over = Math.min(over, whole); } else { below = Math.min(below, whole); }
            }
        }
    }

    /** Half the depth of the face of a cliff {@code high} metres high, its benches included. */
    private static float face(float high) { return Math.min(5.4f, .5f + .135f * high); }

    /**
     * The profile of a cliff {@code high} metres high: how much of it stands below x metres behind its contour,
     * negative before it. Debris lies at its foot as steep as stones rest, as much of it as {@code cone} says, turf
     * rounds its rim. Where the cliff ends, {@code whole} falling to 0, the slope at its foot climbs up to the rim
     * ({@link #heap}).
     */
    private float cliff(float x, float high, float scree, float cone, float whole) {
        float face = face(high), rim = 1 - Math.min(.12f, 1.1f / high);
        heap = lerp(rim, cone * Math.min(scree, (TOE - face) / (1.4f * high)), whole);
        wall = (rim - heap) * high;
        float low = face - 2 * face * whole, toe = Math.min(TOE, 1.4f * heap * high - low);
        if (x <= -toe) { return 0; }
        if (x < low) {
            float t = (x + toe) / (low + toe), hollow = .75f * whole;
            return heap * t * (1 - hollow + hollow * t);
        }
        if (x < face) {
            float t = (x - low) / (face - low);
            return lerp(heap, rim, lerp(t, smooth(t), .4f));
        }
        float t = Math.min(1, (x - face) / CREST);
        return 1 - (1 - rim) * (1 - t) * (1 - t);
    }

    /**
     * Furrows as water draws them: stripes down the slope, broken into cells so that they start, join and end. From -1
     * in a furrow to 1 on a back; {@code turn} takes how the ground falls away across them. (sideX, sideY) runs across
     * the slope, all lengths in furrows.
     */
    private float furrow(float x, float y, float sideX, float sideY) {
        int ix = (int) Math.floor(x), iy = (int) Math.floor(y);
        float sum = 0, across = 0, weight = 0;
        for (int cy = iy - 1; cy <= iy + 1; cy++) {
            for (int cx = ix - 1; cx <= ix + 1; cx++) {
                float dx = x - cx - .2f - .6f * BoardRelief.hash(cx, cy), dy = y - cy - .2f - .6f * BoardRelief.hash(cy + 71, cx - 37);
                float t = 1 - (dx * dx + dy * dy) / 1.96f;
                if (t <= 0) { continue; }
                float w = t * t * t, phase = 6.2831853f * (dx * sideX + dy * sideY);
                sum += w * (float) Math.cos(phase);
                across -= w * (float) Math.sin(phase);
                weight += w;
            }
        }
        turn = across / weight;
        return sum / weight;
    }

    /** Rock as joints cut it: flat faces, each set back and turned its own way, that meet in corners. From about -1 to 1, all lengths in faces. */
    private static float facets(float x, float y) {
        int ix = (int) Math.floor(x), iy = (int) Math.floor(y);
        float sum = 0, weight = 0;
        for (int cy = iy - 1; cy <= iy + 1; cy++) {
            for (int cx = ix - 1; cx <= ix + 1; cx++) {
                float dx = x - cx - .15f - .7f * BoardRelief.hash(cx + 13, cy), dy = y - cy - .15f - .7f * BoardRelief.hash(cy - 29, cx + 5);
                float d = dx * dx + dy * dy;
                if (d > 1.2f) { continue; }
                float w = (float) Math.exp(-14 * d);
                sum += w * (2 * BoardRelief.hash(cx - 47, cy + 83) - 1 + dx * (3 * BoardRelief.hash(cx + 7, cy + 61) - 1.5f)
                      + dy * (3 * BoardRelief.hash(cx + 97, cy - 19) - 1.5f));
                weight += w;
            }
        }
        return sum / weight;
    }

    /**
     * How far the rock's masses stand out over a place on a face: joints that lean a little cut it into buttresses and
     * alcoves and those into smaller ones, and each series of beds, from bench to bench, has joints of its own.
     */
    private static float masses(float x, float y, float z, int family) {
        float series = BoardRelief.series(x, y, z, family), part = series - (float) Math.floor(series);
        int bed = (int) Math.floor(series);
        float own = bedded(x, y, z, bed);
        if (part < .2f) { own = lerp(bedded(x, y, z, bed - 1), own, smooth(.5f + part / .4f)); }
        if (part > .8f) { own = lerp(own, bedded(x, y, z, bed + 1), smooth((part - .8f) / .4f)); }
        return own + 1.3f * facets((x + .3f * z) / 11, (y - .2f * z) / 11) + .8f * facets((x - .25f * z) / 4 + 31, (y + .2f * z) / 4);
    }

    private static float bedded(float x, float y, float z, int bed) {
        return 1.4f * facets((x - .2f * z) / 8 + 5.7f * bed, (y + .15f * z) / 8 - 3.1f * bed);
    }

    /** The swell of open ground and the dunes on it: long backs to the wind, short steep faces in its lee. */
    private float open(float x, float y, float roll, float dune) {
        broken = 0;
        float z = .75f * roll * (gradient(x / 21 + 5.7f, y / 21 + 1.1f) + .35f * gradient(x / 7.3f, y / 7.3f));
        if (dune <= 0) { return z; }
        float u = (.83f * x + .56f * y) / 21 + 1.2f * gradient(x / 52 - 9.1f, y / 52 + 3.3f) + .22f * gradient(x / 13 + 2.7f, y / 13);
        float f = u - (float) Math.floor(u), back = f / .72f, lee = (1 - f) / .28f;
        float high = Math.clamp(.6f + 1.3f * gradient(x / 34 + 6.1f, y / 34 - 5.9f), 0, 1);
        broken = Math.min(1, dune) * high * (.7f + .9f * bump(Math.min(1, Math.abs(f - .72f) / .16f)));
        return z + dune * high * (back < 1 ? lerp(back, smooth(back), .7f) : lerp(lee, smooth(lee), .5f));
    }

    /** The bowls and raised rims of impacts in one size, on a grid of {@code cell} metres, clear of the hexes' centres. */
    private float impacts(float x, float y, float cell, float least, float most, float chance) {
        int ix = (int) Math.floor(x / cell), iy = (int) Math.floor(y / cell);
        float z = 0;
        for (int cy = iy - 1; cy <= iy + 1; cy++) {
            for (int cx = ix - 1; cx <= ix + 1; cx++) {
                int seed = cx * 7349 + cy * 1213 + (int) cell;
                if (BoardRelief.hash(seed, 11) >= chance) { continue; }
                float px = (cx + .1f + .8f * BoardRelief.hash(seed, 23)) * cell, py = (cy + .1f + .8f * BoardRelief.hash(seed, 37)) * cell;
                float size = BoardRelief.hash(seed, 41), radius = least + (most - least) * size * size, dx = x - px, dy = y - py;
                float away = length(dx, dy);
                if (away > 2 * radius) { continue; }
                for (Hex hex : all) { radius = Math.min(radius, (length(px - hex.x(), py - hex.y()) - 2.5f) / 1.3f); }
                float t = away / radius * (1 + .12f * gradient(x / 3.1f, y / 3.1f));
                if (radius < .8f * least || t > 1.7f) { continue; }
                // Old ones are worn shallow.
                float age = .45f + .55f * BoardRelief.hash(seed, 53), brink = Math.max(0, 1 - Math.abs(t - 1) / .7f);
                z += radius * age * (t < 1 ? .48f * (float) Math.pow(t, 2.7) - .36f : .12f * brink * brink);
                broken = Math.max(broken, .7f + 1.3f * brink * brink);
                sky *= 1 - .4f * age * (1 - smooth(t));
            }
        }
        return z;
    }

    /** Which way the wind and the water bend the ground over a point, into {@link #windX}; returns the distance to the nearest centre. */
    private float wander(float x, float y) {
        float nearest = Float.POSITIVE_INFINITY;
        for (int i = 0; i < count; i++) {
            float dx = x - hexes[i].x(), dy = y - hexes[i].y();
            nearest = Math.min(nearest, dx * dx + dy * dy);
        }
        nearest = (float) Math.sqrt(nearest);
        // The calm patch round a centre does not wander.
        float loose = smooth((nearest - 3.5f) / 6.5f);
        windX = loose * (gradient(x / 37 + 3.1f, y / 37 - 7.7f) + .4f * gradient(x / 14 - 1.3f, y / 14 + 4.9f));
        windY = loose * (gradient(x / 37 - 11.3f, y / 37 + 2.3f) + .4f * gradient(x / 14 + 8.7f, y / 14 - 6.1f));
        return nearest;
    }

    /** The ground over (x, y), into {@code out}. */
    void at(float x, float y, Spot out) {
        out.x = x;
        out.y = y;
        out.high = out.cliff = out.rock = out.wall = out.busy = 0;
        out.foot = out.rim = 99;
        out.light = 1;
        // A shore can carry a corner out to where no free hex is heard.
        if (!near(x, y, 43)) { near(x, y, Float.POSITIVE_INFINITY); }
        float nearest = wander(x, y), wx = windX, wy = windY, bend = 0, total = 0;
        for (int i = 0; i < count; i++) {
            Hex hex = hexes[i];
            float dx = x - hex.x(), dy = y - hex.y(), t = 1 - (dx * dx + dy * dy) / (REACH * REACH);
            if (!hex.free() || t <= 0) { continue; }
            bend += t * FORMS[hex.family()].spur();
            total += t;
        }
        // Never so far that no hex near here would be heard.
        if (total > 0) { bend /= total * (float) Math.sqrt(1 + (wx * wx + wy * wy) * bend * bend / (total * total * 56)); }
        wx = x + bend * wx;
        wy = y + bend * wy;
        Hex next = null;
        float away = Float.POSITIVE_INFINITY;
        for (int i = 0; i < count; i++) {
            float dx = wx - hexes[i].x(), dy = wy - hexes[i].y(), d = dx * dx + dy * dy;
            if (hexes[i].free() && d < away) {
                away = d;
                next = hexes[i];
            }
        }
        if (away > 22 * 22) {
            // The ground there is that of the nearest one.
            float share = 22 / (float) Math.sqrt(away);
            wx = lerp(next.x(), wx, share);
            wy = lerp(next.y(), wy, share);
        }
        int low = Integer.MAX_VALUE, high = Integer.MIN_VALUE;
        float sum = 0, sumX = 0, sumY = 0;
        float gully = 0, width = 0, crag = 0, scree = 0, roll = 0, dune = 0, pits = 0, worn = 0, most = 0;
        int rock = 0;
        for (int i = 0; i < count; i++) {
            Hex hex = hexes[i];
            weights[i] = 0;
            if (!hex.free()) { continue; }
            float dx = wx - hex.x(), dy = wy - hex.y(), t = 1 - (dx * dx + dy * dy) / (REACH * REACH);
            if (t <= 0) { continue; }
            float w = t * t * t, slope = -6 * t * t / (REACH * REACH);
            weights[i] = w;
            sum += w;
            sumX += slopeX[i] = slope * dx;
            sumY += slopeY[i] = slope * dy;
            low = Math.min(low, hex.level());
            high = Math.max(high, hex.level());
            Form form = FORMS[hex.family()];
            gully += w * form.gully();
            width += w * form.width();
            crag += w * form.crag();
            scree += w * form.scree();
            roll += w * form.roll();
            dune += w * form.dune();
            pits += w * form.pits();
            worn += w * datum[i];
            // The rock of a cliff is that of the ground above it.
            float claim = w * (1 + hex.level() - low);
            if (claim > most) {
                most = claim;
                rock = hex.family();
            }
        }
        gully /= sum; width /= sum; crag /= sum; scree /= sum; roll /= sum; dune /= sum; pits /= sum;
        out.family = rock;
        // Fitted ground below draws its neighbours down to its own edge; above, it stands on its own wall.
        int base = low;
        float deep = 0;
        for (int i = 0; i < count; i++) {
            Hex hex = hexes[i];
            sides[i] = outside(hex, x, y);
            if (hex.free() || hex.level() >= high) { continue; }
            float reach = sides[i];
            if (reach < 12.5f) { low = Math.min(low, hex.level()); }
            // The step down to a water hex runs on to its bed.
            deep = Math.max(deep, hex.depth() * (1 - smooth((reach - 8) / 5)));
        }
        low = Math.max(low, high - LAYERS);
        // Level ground rolls only a mesh's width clear of what is laid on it, whose fitted ground it must not tip. No
        // rock stands out over fitted ground or the board's edge either.
        float open = smooth((nearest - 2) / 5), clear = 1;
        boolean roads = false;
        for (int i = 0; i < count; i++) {
            Hex hex = hexes[i];
            below = 99;
            along(hex, x, y, NONE);
            ways[i] = below;
            roads |= below < 30;
            float beside = hex.free() ? 99 : sides[i], room = Math.min((ways[i] - 20) / 6, hex.level() == NONE ? 99 : (beside - 14) / 6);
            if (room < 1) { open *= smooth(room); }
            if (beside < 3) { clear *= smooth(beside / 3); }
        }
        broken = 0;
        sky = 1;
        float swell = 0;
        if (open > 0) {
            swell = open(x, y, roll, dune) - worn / sum;
            if (pits > 0) {
                swell += impacts(x, y, 21, 3.4f, 7.5f, pits) + impacts(x, y, 9, 1.6f, 3, .8f * pits);
            }
            swell *= open;
        }
        out.busy = open * broken;
        out.light = lerp(1, sky, open);
        if (low == high) {
            out.z = high * level + swell;
            return;
        }
        // One contour per level, and the way down from all of them together.
        int layers = high - low;
        float downX = 0, downY = 0;
        // How near a slope comes to fitted ground, never in a straight line.
        float shy = 4.9f + 2 * gradient(x / 12 + 4.3f, y / 12 - 8.9f) + .7f * gradient(x / 4.7f, y / 4.7f);
        float lastX = 0, lastY = 0;
        for (int k = 0; k < layers; k++) {
            // Without a road or a hex at its level a contour runs with the one below it.
            boolean own = k == 0 || roads;
            float above = 0, ax = 0, ay = 0;
            carried[k] = cleared[k] = 99;
            float higher = 99, lower = 99;
            for (int i = 0; i < count; i++) {
                own |= hexes[i].level() == low + k;
                if (roads && hexes[i].free()) {
                    float centre = length(x - hexes[i].x(), y - hexes[i].y()) - 4;
                    if (hexes[i].level() > low + k) { higher = Math.min(higher, centre); } else { lower = Math.min(lower, centre); }
                }
                if (weights[i] == 0 || hexes[i].level() <= low + k) { continue; }
                above += weights[i];
                ax += slopeX[i];
                ay += slopeY[i];
            }
            if (!own) {
                contour[k] = contour[k - 1];
                sure[k] = sure[k - 1];
                downX += lastX;
                downY += lastY;
                continue;
            }
            lastX = downX;
            lastY = downY;
            boolean natural = low + k >= base;
            float part = Math.clamp(above / sum, 1e-5f, 1 - 1e-5f), odds = natural ? (float) Math.log(part / (1 - part)) : 11;
            float whole = odds, shore = 99;
            // How the distance to the contour grows here: by a metre for each one uphill, less where two slopes meet.
            float upX = 0, upY = 0;
            if (natural) {
                float gx = (ax - part * sumX) / sum, gy = (ay - part * sumY) / sum, l = Math.clamp(odds, -4.5f, 4.5f);
                float growth = (2.1f - .06f * l * l) / (part * (1 - part));
                downX -= gx;
                downY -= gy;
                upX = growth * gx;
                upY = growth * gy;
            }
            for (int i = 0; i < count; i++) {
                Hex hex = hexes[i];
                if (hex.free() || hex.level() > low + k) { continue; }
                shore = Math.min(shore, sides[i]);
                float edge = (sides[i] - shy) / 1.15f;
                if (edge > odds + 3.5f) { continue; }
                float both = smoothMin(odds, edge, 3.5f);
                float pull = Math.clamp((odds - both) / 2 + .1f, 0, 1);
                float dx = hex.x() - x, dy = hex.y() - y, far = length(dx, dy);
                downX += .003f * pull * dx;
                downY += .003f * pull * dy;
                upX = lerp(upX, -dx / far, pull);
                upY = lerp(upY, -dy / far, pull);
                odds = both;
            }
            // Higher fitted ground beside the lower one ends on this ground's own level: there the slope starts from their corner.
            for (int i = 0; i < count && odds < whole; i++) {
                Hex hex = hexes[i];
                if (hex.free() || hex.level() <= low + k || hex.level() == NONE) { continue; }
                float edge = Math.min(whole, Math.min(shy, shore) - sides[i]) / 1.15f;
                if (edge < odds - 2) { continue; }
                odds = Math.min(whole, -smoothMin(-odds, -edge, 2));
            }
            sure[k] = (float) Math.sqrt(upX * upX + upY * upY + 1e-6f);
            float parted = 1;
            if (roads) {
                below = over = 99;
                for (int i = 0; i < count; i++) {
                    if (ways[i] >= 30 || !hexes[i].free() && hexes[i].level() > low + k) { continue; }
                    float kept = below;
                    along(hexes[i], x, y, low + k + .5f);
                    // Fitted ground keeps its roads clear by itself, but one that climbs out of it ends on this ground.
                    if (!hexes[i].free()) { below = kept; }
                }
                // The ground of a road that leads onto a bridge ends at the hex's edge, not in a round end under the deck.
                over += 20 * Math.max(0, -shore);
                // Where one road climbs from below to above there is nothing between the two.
                parted = smooth((over + below - 2 * ROAD) / 4);
                carried[k] = lerp(99, Math.max(0, over - ROAD), parted);
                cleared[k] = lerp(99, Math.max(0, below - ROAD), parted);
                room[k] = Math.max(.5f, Math.min(higher, carried[k]) + Math.max(0, Math.min(Math.min(lower, shore), cleared[k])));
            }
            // Slopes keep clear of a road on either side of them; where it climbs they cross it at its own height, those
            // down to fitted ground too.
            if (roads && (natural || parted < 1)) {
                float limit = (below - ROOM) / 1.15f, least = (ROOM - over) / 1.15f;
                if (least > limit) { least = limit = (least + limit) / 2; }
                if (!natural) {
                    // Anywhere else those follow the fitted ground alone.
                    limit += 40 * parted;
                    least -= 40 * parted;
                }
                if (limit < odds + 1) { odds = smoothMin(odds, limit, 1); }
                if (least > odds - 1) { odds = -smoothMin(-odds, -least, 1); }
            }
            contour[k] = metres(odds);
            lastX = downX - lastX;
            lastY = downY - lastY;
        }
        float steep = (float) Math.sqrt(downX * downX + downY * downY + 1e-5f);
        downX /= steep;
        downY /= steep;
        // An authored cliff breaks the ground however low its step is and dies out over half a hex.
        float authored = 1;
        for (int i = 0; i < count; i++) {
            float[] middles = hexes[i].cliffs();
            for (int j = 0; j < middles.length; j += 2) { authored *= smooth((length(wx - middles[j], wy - middles[j + 1]) - 6) / 8); }
        }
        authored = 1 - authored;
        // Debris gathers in cones, between which the rock stands on the ground.
        float cone = Math.clamp(1.35f - 3.2f * Math.abs(gradient(x / 15 - 5.3f, y / 15 + 9.1f)), .3f, 1.1f);
        float mood = gradient(x / 26 - 3.9f, y / 26 + 8.3f);
        // One steep edge by itself stays a bank unless it is very high: walls of rock run on over several.
        float steeps = 0;
        for (int i = 0; i < scarps.length; i += 2) { steeps += bump(Math.min(1, length(wx - scarps[i], wy - scarps[i + 1]) / 30)); }
        float runs = smooth((steeps - .8f) / 1.5f), outcrop = lerp(.95f, Math.min(1.5f * gradient(x / 38 + 7.3f, y / 38 - 2.9f), .15f), runs);
        // Ground that breaks into rock early has sharp crests, softer ground round ones.
        float sharp = Math.clamp((2.5f - crag) / 1.4f, .3f, 1);
        // Where fitted ground ends the free ground takes over its profile.
        float tie = 0;
        for (int e = 0; e < ties.length; e++) {
            Vector3 rim = ends[e].rim(), foot = ends[e].foot();
            ties[e] = 1 - smooth((BoardRelief.distance(x, y, rim.x, rim.y, foot.x, foot.y) - .5f) / 8);
            tie = Math.max(tie, ties[e]);
        }
        float z = low * level, wear = 0, face = 0, risen = 0, left = 0, fan = 0;
        // The rock's masses, joints and beds run straight up a face; the contours of one step share them.
        float held = 0, claims = 0, fromRim = 0, bottom = 0, steps = 0, stretch = 0, tight = 1;
        float together = 0, under = 0, wet = 0, apart = 0;
        // The heights in the steps here and the ways to them (Spot#foot).
        float above = 0, beneath = 0, rise = 99, drop = 99, stone = 0;
        for (int k = 0; k < layers; k++) {
            float d = contour[k], bed = 0, crowd = sure[k];
            if (tie == 0 && Math.abs(d) > 13.5f && Math.min(carried[k], cleared[k]) > 25) {
                // Far from its contour a step is done or not begun.
                if (d > 0) { z += level; }
                continue;
            }
            // Contours that run within a few metres of this one are one step with it.
            if (k > 0 && d == contour[k - 1]) {
                under++;
            } else {
                together = under = wet = apart = 0;
                for (int j = 0; j < layers; j++) {
                    float same = Math.max(0, 1 - Math.abs(contour[j] - d) / 3.5f);
                    together += same;
                    // One comes in from afar before it counts.
                    if (same < 1) { apart += (1 - same) * smooth((12 - Math.abs(contour[j])) / 3); }
                    if (j == 0) { wet = deep * same; }
                    if (j < k) { under += same; }
                }
            }
            float edge = 2;
            // A step's crest is short and its foot long; a run of steps leans into one hillside.
            float run = Math.min(1, apart), half = Math.min(9.4f, width * (1 + .3f * mood) * (1 + .25f * smooth(together - 1)));
            half = lerp(half, 10.5f, run);
            // Where the contours of a wall crowd it is steeper than its step.
            float steepness = (together + wet) * lerp(1, Math.clamp(sure[k], 1, 1.6f), runs);
            float cliffs = Math.max(smooth((steepness - crag - outcrop) / 1.1f), authored);
            float tall = Math.max(1, together), back = 0;
            if (cliffs > 0) {
                // A bank that only happens to break is scarred: the rock stands back in it, not out of it.
                back = Math.min(2.2f, .11f * tall * level) + 1.2f * (1 - Math.max(smooth((steepness - crag) / .7f), authored));
                edge = back + face(tall * level);
            }
            if (carried[k] < 25 || cleared[k] < 25) {
                // The ground carries all of a road above and leaves all of one below free: a cliff's rim and foot, or the
                // upper and the lower part of a bank, come no nearer. Where that leaves less room than the slope takes, down
                // to a fitted edge too, it is steeper.
                float rim = lerp(ROOM - ROAD, edge + CREST, cliffs), foot = lerp(ROOM - ROAD, 9, cliffs), steeper = Math.max(1, (rim + foot) / room[k]);
                float least = rim - carried[k] * steeper, limit = cleared[k] * steeper - foot, bound = smooth(Math.max(least - d, d - limit) / 2 + .5f);
                crowd = lerp(crowd, Math.max(crowd, steeper), bound);
                tight = Math.max(tight, lerp(1, steeper, bound));
                if (limit < d + 1) { d = smoothMin(d, limit, 1); }
                if (least > d - 1) { d = -smoothMin(-d, -least, 1); }
            }
            // A step counts for the light and the cover only between its foot and its rim.
            float within = smooth((d + 11) / 2) * smooth((9.5f - d) / 2);
            float t = Math.clamp((d + half) / (2 * half), 0, 1), step = lerp(lerp(lerp(smooth(t), t, .55f), t * t * (1.5f - .5f * t), sharp), t, .8f * run);
            if (cliffs > 0) {
                float foot = (low + k - under) * level;
                float part = cliff(d - back, tall * level, 1.4f * scree, cone, cliffs), done = part * tall - under;
                // Its rock shows above the debris. That of a whole cliff is stone too, elsewhere grass and earth climb up to the face.
                float near = smooth((13.5f - Math.abs(d)) / 4), shown = smooth((part - heap) * tall * level / 1.5f);
                float bare = smooth((wall - 1.4f) / 1.8f) * lerp(smooth((cliffs - .45f) / .4f), 1, shown);
                stone = Math.max(stone, near * smooth((cliffs - .2f) / .5f));
                out.cliff = Math.max(out.cliff, near * smooth((cliffs - .35f) / .4f) * tall * level);
                // On a narrow ridge or in a cleft the two faces' rock would run into each other, and where the contours
                // crowd it must not fall back to the ground behind it faster than that ground runs on.
                if (stretch == 0) {
                    wander(x + .5f * downX, y + .5f * downY);
                    stretch = Math.max(1, ((x + .5f * downX + bend * windX - wx) * downX + (y + .5f * downY + bend * windY - wy) * downY) / .5f);
                }
                float growth = crowd * stretch, fade = Math.clamp(5 * growth, 6.5f, 10.5f);
                float hold = bare * lerp(.3f, 1, smooth((cliffs - .4f) / .5f)) * clear * smooth(1 + (2.9f - Math.abs(d - back)) / fade) * Math.min(1, .4f + .2f * tall)
                      * smooth((growth - .5f) / .6f) * Math.min(1, 1.5f / growth) * smooth(Math.min((nearest - 1.5f) / 4, Math.min(carried[k], cleared[k]) / 3)), claim = hold * hold;
                held += hold;
                claims += claim;
                fromRim += claim * d;
                bottom += claim * foot;
                steps += claim * tall;
                step = lerp(step, Math.clamp(done, 0, 1), smooth(cliffs * 3));
                bed = cliffs * within * shown;
                face = Math.max(face, bed);
                // Behind its rim the next bank may begin, which is none of its rock.
                out.rock = Math.max(out.rock, bare * within * smooth((1 - part) * tall * level * 2));
                if (cliffs > .5f && tall > 1.5f) { out.wall = Math.max(out.wall, Math.min(part, 1 - part) * tall * level); }
            }
            if (tie > 0) {
                float ground = (low + k) * level, taken = 0, shape = 0;
                for (int e = 0; e < ties.length; e++) {
                    if (ties[e] == 0 || ends[e].foot().z > ground + .1f || ends[e].rim().z < ground + .9f * level) { continue; }
                    taken += ties[e];
                    shape += ties[e] * Math.clamp((ends[e].height(x, y) - ground) / level, 0, 1);
                }
                if (taken > 0) { step = lerp(step, shape / taken, Math.min(1, taken)); }
            }
            z += step * level;
            above += within * step * level;
            beneath += within * (1 - step) * level;
            risen += bed * step * level;
            left += bed * (1 - step) * level;
            wear += (1 - cliffs) * bump(Math.min(1, (d - .5f) / half));
            fan += bump(Math.min(1, (d + .75f * half) / 4)) * (1 + cliffs);
            float crest = lerp(sharp, 1, cliffs), rimAt = lerp(half, edge, cliffs);
            out.busy = Math.max(out.busy, within * Math.min(1, 2 * bump(d / 9.5f) + 1.6f * cliffs) + crest * bump((d - rimAt) / 2.2f) * (1 - run));
            // On the far side of a step its foot or its rim is soon out of reach.
            float rim = lerp(.8f * half, edge, cliffs), toe = -lerp(.8f * half, 8.5f, cliffs);
            drop = Math.min(drop, d > toe ? Math.max(0, d - rim) : 5 * (toe - d));
            rise = Math.min(rise, d < rim ? Math.max(0, toe - d) : 5 * (d - rim));
        }
        float hollow = 0;
        if (wear + fan > .01f) {
            float broad = furrow(x / 8.5f, y / 8.5f, -downY, downX), lean = .7f * turn;
            float sideX = -downY + lean * downX, sideY = downX + lean * downY, length = (float) Math.sqrt(1 + lean * lean);
            float small = furrow(x / 3.7f + 19, y / 3.7f - 7, sideX / length, sideY / length);
            // Sharp lines between round backs; what the water carries off fans out at the foot. A soft bank is too low for deep
            // ones and a high one too steep.
            gully *= lerp(.35f, 1, Math.max(sharp, smooth((above + beneath) / level - 1)))
                  * Math.min(1, 2 * level / (above + beneath)) * Math.clamp(.6f + 1.6f * gradient(x / 27 - 8.3f, y / 27 + 5.9f), .1f, 1.3f);
            float backs = (float) Math.sqrt(Math.max(0, .5f + .5f * broad)) + .36f * (float) Math.sqrt(Math.max(0, .5f + .5f * small)) - .95f;
            z += (1 - tie) * gully * backs * (1.5f * Math.min(1.4f, wear) - .5f * Math.min(1, fan));
            hollow = Math.max(0, -backs) * Math.min(1, wear);
        }
        if (face > 0) {
            // A hard bed at the top carries the rim further out, a soft one leaves it as it is. Low walls have low benches,
            // and one squeezed in beside a road has no room for any.
            float whole = Math.min(1, (risen + left) / 14) * Math.clamp(2.5f - 1.5f * tight, 0, 1), shift = (1 - tie) * face * whole * whole * (BoardRelief.ledge(x, y, z, rock) - z);
            shift = shift > 0 ? Math.min(shift, left) : Math.max(shift, -risen) * smooth(left / 6);
            z += shift;
            above += shift;
            beneath -= shift;
        }
        if (claims > 0) {
            fromRim /= claims;
            bottom /= claims;
            steps /= claims;
            float fx = x + fromRim * downX, fy = y + fromRim * downY, at = Math.clamp(z, bottom, bottom + steps * level);
            float own = (1 - tie) * claims / held, stands = own * Math.clamp(smooth((steps - .5f) / 1.8f) * lerp(1.8f, 1, smooth((steps - 4) / 4)) * masses(fx, fy, at, rock)
                  + BoardRelief.rock(fx, fy, at, bottom, bottom + steps * level, Math.max(steps + deep, 3) * level, rock), -2.2f, 2.4f);
            // What stands out at the very rim breaks off.
            if (stands > 0) { stands *= lerp(.4f, 1, smooth((bottom + steps * level - at) / 4)); }
            // Less of the sky reaches what stands back between the buttresses, which shows them on a face in the shade too.
            out.light *= 1 - .11f * Math.max(0, own - stands);
            out.x += downX * stands;
            out.y += downY * stands;
        }
        out.z = z + swell * (1 - face);
        out.foot = Math.min(99, above + rise);
        out.rim = Math.min(99, beneath + drop);
        out.high = above + beneath;
        // A desert's debris is paler than its ground: it gives way in patches on the scree, not where the level ground begins.
        if (rock == BoardScene.Surface.DESERT.ordinal()) { out.rock *= smooth(out.foot / 1.2f); }
        float contact = 1 - lerp(.16f, .4f, out.rock) * (float) Math.exp(-out.foot / 1.7f);
        out.light = Math.clamp(out.light * contact * (1 - .3f * hollow), .4f, 1);
        // A bank of earth shows its shape down to its foot; only a cliff's scree is shaded as the ground it runs into.
        float whole = out.foot + out.rim, least = .46f * (1 - tie) * (1 - stone) * whole;
        if (out.foot < least) {
            out.foot = least;
            out.rim = whole - least;
        }
        // The wind bares the rims of snowy cliffs, but no bank.
        if (rock == BoardScene.Surface.SNOW.ordinal()) { out.rim = Math.max(out.rim, 6.5f * (1 - stone)); }
    }
}
