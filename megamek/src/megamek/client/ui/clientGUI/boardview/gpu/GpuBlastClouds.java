/* Copyright (C) 2026 The MegaMek Team. SPDX-License-Identifier: GPL-3.0-or-later */
package megamek.client.ui.clientGUI.boardview.gpu;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.ToDoubleFunction;
import java.util.stream.IntStream;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

import megamek.client.ui.clientGUI.boardview.BoardMarker;
import megamek.common.board.Coords;
import megamek.common.planetaryConditions.Atmosphere;
import org.megamek.render.math.BoundingBox;
import org.megamek.render.math.Color;
import org.megamek.render.math.Vector3;

/**
 * The clouds of the live blasts, played from recorded flows (smoke-fill.glsl): which moment of which recording each shows
 * now, how large, where the wind has pushed it and what it is made of.
 */
final class GpuBlastClouds {
    /** The recorded flows, in the order they lie in the file. */
    enum Flow { NUCLEAR, FRONT, CURTAIN }

    /**
     * One blast's cloud now: {@code scale} world units per recorded metre and {@code seconds} on the recording's clock, of
     * the {@code vapour} the fire made, {@code tall} times as high and {@code hot} times as hot as the recording. What it
     * lifted has the colour of the ground there ({@link #soils}), darker by the share {@code dark}. {@code gone}, from 0 to 1,
     * tells how far the wind has carried it off. A front that is {@code hot} is torn into tongues at its rim.
     */
    record Cloud(Flow flow, Vector3 foot, float seconds, float scale, int seed, float opacity, Color vapour, float tall, float hot, float dark, float gone) { }

    /** What the fire of a nuclear warhead makes, and of an orbital bombardment, which throws up more earth than it burns. */
    static final Color VAPOUR = new Color(.30f, .272f, .238f, 1), EARTH = new Color(.29f, .245f, .20f, 1), PALE = new Color(.405f, .368f, .325f, 1);
    static final Color SPRAY = new Color(.48f, .50f, .50f, 1), MASONRY = new Color(.39f, .375f, .355f, 1);

    /** The colour of the dust a blast lifts here: of the ground, of the walls that stood on it, spray from open water. */
    static Color soil(BoardScene.Tile tile) {
        if (tile.waterDepth() > 0) { return SPRAY; }
        if (tile.footing().objects().stream().anyMatch(one -> switch (one.kind()) { case BUILDING, INDUSTRIAL, FUEL_TANK -> true; default -> false; })) { return MASONRY; }
        return switch (tile.surface()) {
            case SAND, DESERT -> new Color(.55f, .45f, .33f, 1);
            case MARS -> new Color(.54f, .32f, .20f, 1);
            case SNOW -> new Color(.84f, .87f, .91f, 1);
            case CONCRETE -> MASONRY;
            case ROCK, LUNAR -> new Color(.38f, .365f, .345f, 1);
            case VOLCANO -> new Color(.27f, .25f, .24f, 1);
            default -> new Color(.40f, .34f, .27f, 1);
        };
    }

    private record Moment(float time, float half, float height, float speed) { }
    /** Where a recording lies: its first moment and layer, layers per moment, cells across, tiles in a row and cells up. */
    private record Run(int first, int layer, int kinds, int cells, int row, int deep, List<Moment> moments) { }

    /** What a blast left hanging, as its marker tells it. Its age follows the marker's, a round in two seconds. */
    private static final class Dust {
        BoardMarker marker;
        float age, shown, level;
    }

    static final int FLOATS = 48, HEADER = 44, FLOWING = 8, MOST = 16, SIDE = 960, SOILS = 96, NUCLEAR_REACH = 8;
    /** Metres: how far below the blast's own ground its dust still fills a valley, and the height over which it thins to a third. */
    private static final float VALLEY = 42, LAYER = 17;
    final int layers, moments;
    /** The recorded moments, until the graphics card has them. */
    ByteBuffer blocks, flow;
    private final List<Run> runs = new ArrayList<>();
    private final Map<Coords, Dust> dust = new HashMap<>();
    private float aged = Float.NaN;
    private boolean airless;
    /** The board whose ground colours the dust has, and that map's lower edge and size in the world; it begins at x 0. */
    private BoardScene mapped;
    private float mapY, mapWidth, mapHeight;
    private final ByteBuffer soils = ByteBuffer.allocateDirect(2 * SOILS * SOILS * 4);
    private final float[][] colour = new float[3][SOILS * SOILS];
    private final float[] sums = new float[SOILS + 1];

    GpuBlastClouds(Path file) throws IOException {
        var data = ByteBuffer.wrap(Files.readAllBytes(file)).order(ByteOrder.LITTLE_ENDIAN);
        if (data.getInt() != 0x424c5354) { throw new IOException("Not a blast recording: " + file); }
        moments = data.getInt();
        layers = data.getInt();
        for (int i = data.getInt(); i > 0; i--) {
            runs.add(new Run(data.getInt(), data.getInt(), data.getInt(), data.getInt(), data.getInt(), data.getInt(), new ArrayList<>()));
        }
        for (int i = 0, run = 0; i < moments; i++) {
            if (run + 1 < runs.size() && runs.get(run + 1).first == i) { run++; }
            runs.get(run).moments.add(new Moment(data.getFloat(), data.getFloat(), data.getFloat(), data.getFloat()));
        }
        int size = SIDE * SIDE / 2;
        blocks = ByteBuffer.allocateDirect(layers * size);
        // Each layer is packed for itself, so that all cores unpack them; the speeds follow as they are.
        int[] from = new int[layers + 1];
        from[0] = data.position() + 4 * layers;
        for (int i = 0; i < layers; i++) { from[i + 1] = from[i] + data.getInt(); }
        IntStream.range(0, layers).parallel().forEach(i -> {
            var layer = new byte[size];
            var inflater = new Inflater();
            try {
                inflater.setInput(data.array(), from[i], from[i + 1] - from[i]);
                if (inflater.inflate(layer) != size) { throw new IllegalStateException("Short layer in " + file); }
            } catch (DataFormatException broken) { throw new IllegalStateException("Broken layer in " + file, broken); }
            finally { inflater.end(); }
            blocks.put(i * size, layer);
        });
        flow = data.slice(from[layers], data.capacity() - from[layers]);
    }

    /** Whether a board's markers announce a strike whose clouds are drawn, or tell of the dust that one left. */
    static boolean marked(List<BoardMarker> markers) {
        return markers.stream().anyMatch(marker -> switch (marker.kind()) {
            case NUKE_INCOMING, ORBITAL_INCOMING, BLAST_DUST -> true;
            default -> false;
        });
    }

    float length(Flow flow) { return runs.get(flow.ordinal()).moments.getLast().time; }

    /**
     * Brings the dust in line with the board's markers ({@link BoardMarker.Kind#BLAST_DUST}): {@code settled} tells how much
     * of a live blast's cloud has turned into it, all where none is live, and it thins from round to round. None over water.
     * In a vacuum nothing hangs: the earth a nuclear blast threw up lies about it in rays instead.
     */
    void settle(BoardScene scene, BoardAtmosphere.Settings sky, float seconds, ToDoubleFunction<Coords> settled) {
        float elapsed = Float.isNaN(aged) ? 0 : Math.clamp(seconds - aged, 0, .1f);
        aged = seconds;
        dust.values().forEach(one -> one.marker = null);
        airless = !sky.pressure().isDenserThan(Atmosphere.TRACE);
        for (BoardMarker marker : scene.markers()) {
            if (marker.kind() != BoardMarker.Kind.BLAST_DUST || airless && marker.density() < NUCLEAR_REACH) { continue; }
            var tile = scene.tile(marker.coords());
            if (tile == null || tile.waterDepth() > 0) { continue; }
            var one = dust.computeIfAbsent(marker.coords(), at -> { 
                var fresh = new Dust();
                fresh.age = marker.age();
                fresh.level = Math.max(marker.elevation(), around(scene, at, marker.density()));
                return fresh;
            });
            if (one.marker == null || marker.density() > one.marker.density()) { one.marker = marker; }
        }
        dust.entrySet().removeIf(entry -> {
            var one = entry.getValue();
            if (one.marker == null) { return true; }
            one.shown = (float) settled.applyAsDouble(entry.getKey());
            one.age += Math.clamp(one.marker.age() - one.age, -elapsed, elapsed) * .5f;
            return false;
        });
    }

    /** How much still smoulders about a nuclear blast's ground zero: less with every round, as long as its dust hangs. */
    float embers() {
        return (float) dust.values().stream().filter(one -> !airless && one.marker.density() >= NUCLEAR_REACH).mapToDouble(one -> .62 - .14 * one.age).max().orElse(0);
    }

    /** The mean level of the ground within so many hexes: what a cloud stands on where its blast has dug a crater. */
    static float around(BoardScene scene, Coords at, int hexes) {
        return (float) scene.tiles().stream().filter(tile -> tile.coords().distance(at) <= hexes).mapToInt(BoardScene.Tile::elevation).average().orElse(0);
    }

    /** How much of the light the dust takes from straight above: a veil at the blast, never a wall like real smoke. */
    static float veil(int reach, float age, BoardAtmosphere.Settings sky) {
        var weather = sky.effects();
        float left = Math.max(0, 1 - age / BoardMarker.dustRounds(reach));
        return .25f * Math.min(1, .35f + reach / 14f) * (float) Math.pow(left, 1.3f) * (sky.pressure().isThin() ? .5f : 1)
              * (1 - .7f * Math.max(weather.rain(), weather.snow())) / (1 + .6f * weather.wind() * age);
    }

    /**
     * The board from above as its dust knows it, or null while nothing has changed: the dust's colour and the ground's level
     * plus 64, a byte each. Dust that has travelled is mixed: the colours run into one another over some 60 m, and in the
     * second half of the map over four times that.
     */
    ByteBuffer soils(BoardScene scene) {
        if (scene == mapped) { return null; }
        boolean same = mapped != null && scene.width() == mapped.width() && scene.height() == mapped.height();
        for (int i = 0; same && i < scene.tiles().size(); i++) {
            var now = scene.tiles().get(i);
            var then = mapped.tiles().get(i);
            same = now == then || now.ground() == then.ground() && now.footing() == then.footing() && now.waterDepth() == then.waterDepth();
        }
        mapped = scene;
        if (same) { return null; }
        mapY = BoardGeometry.centerY(new Coords(0, scene.height()));
        mapWidth = BoardGeometry.centerX(new Coords(scene.width(), 0));
        mapHeight = -mapY;
        var colours = new IdentityHashMap<BoardScene.Tile, Color>();
        Color last = VAPOUR;
        int level = 0;
        for (int y = 0; y < SOILS; y++) {
            for (int x = 0; x < SOILS; x++) {
                var tile = BoardGeometry.tile(scene, (x + .5f) / SOILS * mapWidth, mapY + (y + .5f) / SOILS * mapHeight);
                if (tile != null) { last = colours.computeIfAbsent(tile, GpuBlastClouds::soil); level = tile.elevation(); }
                int at = y * SOILS + x;
                colour[0][at] = last.r;
                colour[1][at] = last.g;
                colour[2][at] = last.b;
                soils.put(4 * at + 3, (byte) Math.clamp(level + 64, 0, 255));
            }
        }
        float across = SOILS * BoardRelief.metres(1) / mapWidth, up = SOILS * BoardRelief.metres(1) / mapHeight;
        for (int half = 0; half < 2; half++) {
            float metres = half == 0 ? 20 : 75;
            for (int c = 0; c < 3; c++) {
                for (int i = 0; i < 2; i++) {
                    mix(colour[c], 1, SOILS, Math.max(1, Math.round(metres * across)));
                    mix(colour[c], SOILS, 1, Math.max(1, Math.round(metres * up)));
                }
                for (int at = 0; at < SOILS * SOILS; at++) { soils.put(4 * (half * SOILS * SOILS + at) + c, (byte) (255 * colour[c][at])); }
            }
        }
        return soils;
    }

    /** Gives every cell of a line the mean of those within {@code radius}, for all lines. */
    private void mix(float[] map, int step, int line, int radius) {
        for (int l = 0; l < SOILS; l++) {
            for (int i = 0; i < SOILS; i++) { sums[i + 1] = sums[i] + map[l * line + i * step]; }
            for (int i = 0; i < SOILS; i++) {
                int from = Math.max(0, i - radius), to = Math.min(SOILS, i + radius + 1);
                map[l * line + i * step] = (sums[to] - sums[from]) / (to - from);
            }
        }
    }

    boolean dusty() { return dust.values().stream().anyMatch(one -> one.shown > 0); }

    /** Writes the frame's light and its clouds, grows bounds by them and returns how many there are. */
    int pack(List<Cloud> clouds, List<GpuLavaLighting.Source> fires, boolean withDust, BoardAtmosphere.Lighting light, BoardAtmosphere.Settings sky, float seconds, float windSeconds, float[] out, BoundingBox bounds) {
        Vector3 sun = light.direction();
        put(out, 16, -sun.x, -sun.y, -sun.z, BoardGeometry.level());
        // The colours of the clouds are set for a day. At night the view opens up for the ground, and has to for them too.
        float eye = Math.max(1, light.exposure(sky.exposure()) / 1.4f);
        Color direct = light.direct(), above = light.ambient(), ground = light.groundLight();
        put(out, 20, direct.r * eye, direct.g * eye, direct.b * eye, 1 / BoardRelief.metres(1));
        if (withDust && airless) { clouds = withRays(clouds); }
        int count = Math.min(FLOWING, clouds.size());
        var fire = fires.stream().max(Comparator.comparingDouble(GpuLavaLighting.Source::power)).orElse(null);
        if (fire == null) { put(out, 36, 0, 0, 0, 1e6f); }
        else {
            put(out, 36, fire.position().x, fire.position().y, fire.position().z, 1 / fire.size());
            put(out, 40, fire.color().x, fire.color().y, fire.color().z, fire.power());
        }
        put(out, 32, 0, mapY, 1 / mapWidth, 1 / mapHeight);
        put(out, 28, ground.r * .2f * eye, ground.g * .18f * eye, ground.b * .13f * eye, seconds % 3600);
        var wind = sky.effects().windVector(new Vector3());
        int small = 0, flat = 0;
        boolean tall = false;
        bounds.inf();
        for (int i = 0; i < count; i++) {
            var cloud = clouds.get(i);
            var recording = runs.get(cloud.flow.ordinal());
            var run = recording.moments;
            int k = 0;
            while (k < run.size() - 2 && run.get(k + 1).time <= cloud.seconds) { k++; }
            var a = run.get(k);
            var b = run.get(k + 1);
            float share = Math.clamp((cloud.seconds - a.time) / (b.time - a.time), 0, 1);
            float half = a.half + share * (b.half - a.half), height = a.height + share * (b.height - a.height);
            int at = HEADER + i * FLOATS, layer = recording.layer + k * recording.kinds;
            float turn = GpuArtilleryBlast.random(cloud.seed, 1) * 6.2832f;
            put(out, at, cloud.foot.x, cloud.foot.y, cloud.foot.z, 1 / cloud.scale);
            // Lobes of low dust run ahead of the recorded rim.
            if (recording.kinds == 1) { half *= 1.2f; }
            put(out, at + 4, half, height, (float) Math.cos(turn), (float) Math.sin(turn));
            // The first front lies flat on the bottom of the live volumes, further ones in a stack above its far corner. The first
            // strike's cloud stands on it, small ones beside that.
            int kinds = recording.kinds > 1 ? 1 : 0;
            if (cloud.flow == Flow.FRONT && flat == 0) { flat++; put(out, at + 8, 0, 0, 0, kinds); put(out, at + 12, 192, 192, 24, 0); }
            else if (cloud.flow == Flow.FRONT && flat <= 5) { put(out, at + 8, 0, 128, 24 * flat++, kinds); put(out, at + 12, 128, 128, 24, 0); }
            else if (cloud.flow != Flow.FRONT && !tall) { tall = true; put(out, at + 8, 0, 0, 24, kinds); put(out, at + 12, 96, 96, 96, 0); }
            else {
                put(out, at + 8, 128 + (small & 1) * 64, (small >> 1 & 1) * 64, 24 + (small >> 2) * 64, kinds);
                put(out, at + 12, 64, 64, 64, 0);
                small++;
            }
            out[at + 15] = GpuArtilleryBlast.random(cloud.seed, 2);
            put(out, at + 16, recording.cells, recording.deep, recording.row, recording.first + k);
            put(out, at + 20, layer, layer + recording.kinds, share, cloud.seconds - a.time);
            put(out, at + 24, a.half, a.height, b.half, b.height);
            put(out, at + 28, a.speed, b.speed, Math.max(0, b.time - cloud.seconds), cloud.tall);
            // Metres a second at the cloud's top, 14 in a full wind.
            float push = 14 * wind.z * cloud.seconds * (1 + 2 * cloud.gone * cloud.gone);
            put(out, at + 32, wind.x * push, wind.y * push, 300, cloud.opacity);
            // An old front does not crumble into flakes, it gets thin.
            boolean front = cloud.flow == Flow.FRONT;
            float old = front ? Math.clamp((cloud.seconds - 2.5f) / 5, 0, 1) : 0, metre = BoardRelief.metres(1);
            // A front much larger than the recorded one still breaks up into lumps of a human measure.
            float finer = front ? (float) Math.pow(Math.max(1, cloud.scale / metre), .75) : 1;
            put(out, at + 36, (front && cloud.hot > 0 ? .07f : .16f) * (1 - .69f * old), .85f - .5f * old, finer / 64, (front ? 7 : 3.6f) * (2 - cloud.opacity));
            put(out, at + 40, cloud.vapour.r, cloud.vapour.g, cloud.vapour.b, cloud.hot);
            if (front) {
                float area = GpuArtilleryBlast.RECORDED_AREA, closed = 1 - Math.clamp((cloud.seconds - 2.4f) / 3.5f, 0, 1);
                put(out, at + 40, GpuArtilleryBlast.shockReach(cloud.seconds, area * metre) / metre, closed * closed * (3 - 2 * closed),
                      .3f + .55f * Math.clamp((cloud.seconds - 1) / 2.5f, 0, 1), cloud.hot);
            }
            // A curtain of thrown earth has no sheet under it; its streaks follow from its clock.
            else if (cloud.flow == Flow.CURTAIN) { put(out, at + 40, 1e6f, 0, 0, Math.max(.2f, cloud.seconds)); }
            // What the fire has sucked up through its stem, and what falls out of it again, is darker than the dust of the streets.
            put(out, at + 44, .13f, .105f, .085f, cloud.dark);
            float reach = half * 1.415f * cloud.scale, lean = 1.6f * 1.45f * push * cloud.scale;
            bounds.ext(cloud.foot.x - reach + Math.min(0, wind.x * lean), cloud.foot.y - reach + Math.min(0, wind.y * lean), cloud.foot.z);
            bounds.ext(cloud.foot.x + reach + Math.max(0, wind.x * lean), cloud.foot.y + reach + Math.max(0, wind.y * lean),
                  cloud.foot.z + height * cloud.scale * cloud.tall);
        }
        if (withDust && !airless) { count = pack(count, wind, sky, windSeconds, out, bounds); }
        put(out, 24, above.r * eye, above.g * eye, above.b * eye, count);
        return count;
    }

    /** The live clouds and, where earlier blasts threw up earth without air, the last moment of that: all of it has landed. */
    private List<Cloud> withRays(List<Cloud> clouds) {
        var all = new ArrayList<>(clouds);
        for (var one : dust.values()) {
            if (one.shown == 0) { continue; }
            var at = one.marker.coords();
            float metre = BoardRelief.metres(1), scale = GpuArtilleryBlast.cloudScale(one.marker.density() * BoardGeometry.height() / metre) * metre;
            all.add(new Cloud(Flow.CURTAIN, BoardGeometry.center(at, one.level), length(Flow.CURTAIN), scale, at.hashCode(),
                  one.shown * Math.clamp((BoardMarker.dustRounds(one.marker.density()) - one.age) / 2, 0, 1), VAPOUR, 1, 1, 0, 0));
        }
        return all;
    }

    /** The dust of earlier blasts: a low layer without a recorded flow, whose lumps the wind carries through it. */
    private int pack(int count, Vector3 wind, BoardAtmosphere.Settings sky, float seconds, float[] out, BoundingBox bounds) {
        float metre = BoardRelief.metres(1), lumps = 1 / 330f;
        var shown = dust.values().stream().filter(one -> one.shown > 0)
              .sorted(Comparator.comparingDouble(one -> -one.marker.density() * veil(one.marker.density(), one.age, sky))).limit(MOST - count).toList();
        for (var one : shown) {
            int at = HEADER + count++ * FLOATS, seed = Objects.hash(one.marker.coords());
            float layer = LAYER * (1 - .18f * one.age), radius = Math.min(620, 40 + 22 * one.marker.density()) * (1 + .12f * one.age), height = VALLEY + 110;
            float away = 45 * wind.z * one.age, blown = (1.5f + 9 * wind.z) * seconds * lumps;
            var foot = BoardGeometry.center(one.marker.coords(), one.level)
                  .add(wind.x * away * metre, wind.y * away * metre, -VALLEY * metre);
            put(out, at, foot.x, foot.y, foot.z, 1 / metre);
            put(out, at + 4, radius, height, 1, 0);
            put(out, at + 8, 0, 0, 0, 2);
            put(out, at + 12, 0, 0, 0, GpuArtilleryBlast.random(seed, 2));
            put(out, at + 20, wind.x * (blown % 1), wind.y * (blown % 1), seconds * .035f % 1, 0);
            put(out, at + 24, VALLEY, layer, 0, 0);
            put(out, at + 28, Math.clamp(one.marker.density() / 3f, 1, 8) * Math.max(0, 1 - one.age / 3), wind.x * (.25f + 1.2f * wind.z), wind.y * (.25f + 1.2f * wind.z), 1);
            put(out, at + 32, 0, 0, 300, one.shown);
            put(out, at + 36, veil(one.marker.density(), one.age, sky) / layer, 0, lumps, 13);
            // Ground zero smoulders for two rounds.
            put(out, at + 40, .16f, .15f, .15f, Math.clamp(1.6f - .8f * one.age, 0, 1) * Math.min(1, one.marker.density() / 12f));
            // What stays longest is the finest: it looks paler than the ground it came from.
            put(out, at + 44, .52f, .49f, .46f, .4f);
            bounds.ext(foot.x - radius * metre, foot.y - radius * metre, foot.z);
            bounds.ext(foot.x + radius * metre, foot.y + radius * metre, foot.z + height * metre);
        }
        return count;
    }

    private static void put(float[] out, int at, float x, float y, float z, float w) {
        out[at] = x;
        out[at + 1] = y;
        out[at + 2] = z;
        out[at + 3] = w;
    }
}
