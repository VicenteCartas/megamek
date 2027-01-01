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
import megamek.common.board.HexTile;
import megamek.common.planetaryConditions.Atmosphere;
import org.megamek.render.math.BoundingBox;
import org.megamek.render.math.Color;
import org.megamek.render.math.Vector3;

/**
 * The clouds of the live blasts, played from recorded flows (smoke-fill.glsl): which moment of which recording each shows
 * now, how large, where the wind has pushed it and what it is made of.
 */
final class GpuBlastClouds {
    /**
     * What shaders call a flow (smoke-cloud.glsl), and where in the file its recordings lie; a carpet of bomblets has none. A
     * wreck burns as fuel does, and the dust of a low or a tall building is earth in the air. Up to eight small ones play at once.
     */
    enum Flow {
        NUCLEAR(4, 0, 1), FRONT(0, 1, 1), FUEL(4, 10, 1), CARPET(1, 0, 0), CURTAIN(2, 2, 1), SHELL(3, 3, 3), WRECK(4, 6, 2), COLLAPSE(3, 8, 1), TOWER(3, 9, 1);
        final int kind, first, several;
        Flow(int kind, int first, int several) { this.kind = kind; this.first = first; this.several = several; }
        boolean small() { return this == SHELL || this == WRECK || falls(); }
        boolean falls() { return this == COLLAPSE || this == TOWER; }
    }

    /**
     * One blast's cloud now: {@code scale} world units per recorded metre and {@code seconds} on the recording's clock, of
     * the {@code vapour} the fire made, {@code tall} times as high and {@code hot} times as hot as the recording. What it
     * lifted has the colour of the ground there ({@link #soils}), darker by the share {@code dark}. {@code gone}, from 0 to 1,
     * tells how far the wind has carried it off. A front that is {@code hot} is torn into tongues at its rim. A carpet's
     * {@code bomblets} each have a place about its foot and a size, in recorded metres, and the second they come down at; every
     * other cloud has none.
     */
    record Cloud(Flow flow, Vector3 foot, float seconds, float scale, int seed, float opacity, Color vapour, float tall, float hot, float dark, float gone, float[] bomblets) {
        Cloud(Flow flow, Vector3 foot, float seconds, float scale, int seed, float opacity, Color vapour, float tall, float hot, float dark, float gone) {
            this(flow, foot, seconds, scale, seed, opacity, vapour, tall, hot, dark, gone, null);
        }
    }

    /** What the fire of a nuclear warhead makes, and of an orbital bombardment, which throws up more earth than it burns. */
    static final Color VAPOUR = new Color(.30f, .272f, .238f, 1), EARTH = new Color(.29f, .245f, .20f, 1), PALE = new Color(.405f, .368f, .325f, 1);
    /** A fuel-air round's mist, and the smoke of burning fuel. */
    static final Color MIST = new Color(.62f, .62f, .58f, 1), SOOT = new Color(.040f, .046f, .042f, 1);
    static final Color SPRAY = new Color(.48f, .50f, .50f, 1);
    /** The dust of concrete, of brick, and of wood with its plaster. */
    static final Color MASONRY = new Color(.39f, .375f, .355f, 1), BRICK = new Color(.41f, .37f, .335f, 1), TIMBER = new Color(.47f, .41f, .33f, 1);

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
    private record Run(int first, int layer, int kinds, int cells, int row, int deep, List<Moment> moments) {
        /** A moment's layer and, in 1024ths, its first tile there: small moments share their layers. */
        float place(int moment) {
            int each = row * row / deep;
            return layer + moment / each * kinds + moment % each * deep / 1024f;
        }
    }

    /** What a blast left hanging, as its marker tells it. Its age follows the marker's, a round in two seconds. */
    private static final class Dust {
        BoardMarker marker;
        float age, shown, level;
    }

    static final int FLOATS = 52, HEADER = 44, FLOWING = 8, MOST = 16, SIDE = 960, SOILS = 96, NUCLEAR_REACH = 8, LIST = HEADER + MOST * FLOATS, BOMBLETS = 480;
    /** Metres: how far below the blast's own ground its dust still fills a valley, and the height over which it thins to a third. */
    private static final float VALLEY = 42, LAYER = 17;
    /** What has to be loaded (VulkanCombat#loadClouds), each more than the one before: for SHELLS the runs from thrown earth to collapses. */
    enum Recordings { NONE, SHELLS, ALL }

    private final boolean all;
    /** The layers here, and how many of the file's lie before them. */
    final int layers;
    private final int skipped;
    final int moments;
    /** The recorded moments, until the graphics card has them. */
    ByteBuffer blocks, flow;
    private final List<Run> runs = new ArrayList<>();
    private final Map<Coords, Dust> dust = new HashMap<>();
    private float aged = Float.NaN;
    private boolean airless;
    private int bomblets;
    /** How long the dust in the air takes to have the colour of changed ground. */
    private static final float RECOLOUR_SECONDS = 5;
    /** The board whose ground colours the dust has, and that map's lower edge and size in the world; it begins at x 0. */
    private BoardScene mapped;
    private float mapY, mapWidth, mapHeight;
    /** The hex under each cell of that map, by its place in the scene, or less than 0. */
    private final int[] hexes = new int[SOILS * SOILS];
    private final ByteBuffer soils = ByteBuffer.allocateDirect(2 * SOILS * SOILS * 4);
    private final float[][] colour = new float[3][SOILS * SOILS];
    /** The colours of the map as the ground gives them and as the dust has them by now, three to a cell. */
    private final float[] wanted = new float[2 * SOILS * SOILS * 3], shown = new float[wanted.length];
    /** For how many more seconds the dust takes on the colours of changed ground, and when it last did. */
    private float recolouring, recoloured;
    private final float[] sums = new float[SOILS + 1];

    GpuBlastClouds(Path file, Recordings wanted) throws IOException {
        var data = ByteBuffer.wrap(Files.readAllBytes(file)).order(ByteOrder.LITTLE_ENDIAN);
        if (data.getInt() != 0x424c5354) { throw new IOException("Not a blast recording: " + file); }
        moments = data.getInt();
        int filed = data.getInt();
        for (int i = data.getInt(); i > 0; i--) {
            runs.add(new Run(data.getInt(), data.getInt(), data.getInt(), data.getInt(), data.getInt(), data.getInt(), new ArrayList<>()));
        }
        for (int i = 0, run = 0; i < moments; i++) {
            if (run + 1 < runs.size() && runs.get(run + 1).first == i) { run++; }
            runs.get(run).moments.add(new Moment(data.getFloat(), data.getFloat(), data.getFloat(), data.getFloat()));
        }
        all = wanted == Recordings.ALL;
        skipped = all ? 0 : runs.get(Flow.CURTAIN.first).layer;
        layers = (all ? filed : runs.get(Flow.FUEL.first).layer) - skipped;
        int size = SIDE * SIDE / 2;
        blocks = ByteBuffer.allocateDirect(layers * size);
        // Each layer is packed for itself, so that all cores unpack them; the speeds follow as they are.
        int[] from = new int[filed + 1];
        from[0] = data.position() + 4 * filed;
        for (int i = 0; i < filed; i++) { from[i + 1] = from[i] + data.getInt(); }
        IntStream.range(0, layers).parallel().forEach(i -> {
            var layer = new byte[size];
            var inflater = new Inflater();
            try {
                inflater.setInput(data.array(), from[skipped + i], from[skipped + i + 1] - from[skipped + i]);
                if (inflater.inflate(layer) != size) { throw new IllegalStateException("Short layer in " + file); }
            } catch (DataFormatException broken) { throw new IllegalStateException("Broken layer in " + file, broken); }
            finally { inflater.end(); }
            blocks.put(i * size, layer);
        });
        flow = data.slice(from[filed], data.capacity() - from[filed]);
    }

    /** How many bomblets the last frame's carpets have, behind its clouds. */
    int bomblets() { return bomblets; }

    /** What a board's markers call for: they announce a strike or artillery fire, or tell of the dust that a blast left. */
    static Recordings recordings(List<BoardMarker> markers) {
        return markers.stream().map(marker -> switch (marker.kind()) {
            case NUKE_INCOMING, ORBITAL_INCOMING -> Recordings.ALL;
            case ARTILLERY_INCOMING, BLAST_DUST -> Recordings.SHELLS;
            default -> Recordings.NONE;
        }).max(Comparator.naturalOrder()).orElse(Recordings.NONE);
    }

    float length(Flow flow) { return runs.get(flow.first).moments.getLast().time; }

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
     * second half of the map over four times that. Where the ground changes under it, as when a town falls, the dust in the
     * air takes on the new colour over {@link #RECOLOUR_SECONDS}.
     */
    ByteBuffer soils(BoardScene scene, float seconds) {
        boolean same = mapped != null && scene.width() == mapped.width() && scene.height() == mapped.height();
        float passed = same ? Math.max(0, seconds - recoloured) : RECOLOUR_SECONDS;
        if (!same) { place(scene); }
        recoloured = seconds;
        for (int i = 0; same && scene != mapped && i < scene.tiles().size(); i++) {
            var now = scene.tiles().get(i);
            var then = mapped.tiles().get(i);
            same = now == then || now.ground() == then.ground() && now.footing() == then.footing() && now.waterDepth() == then.waterDepth();
        }
        mapped = scene;
        if (!same) {
            map(scene);
            recolouring = RECOLOUR_SECONDS;
        }
        if (recolouring <= 0 || passed == 0) { return null; }
        float share = Math.min(1, passed / recolouring);
        recolouring -= passed;
        for (int i = 0; i < shown.length; i++) {
            shown[i] += (wanted[i] - shown[i]) * share;
            soils.put(i / 3 * 4 + i % 3, (byte) (255 * shown[i]));
        }
        return soils;
    }

    /** Lays the map over the board: most of the work, done once beside the frames (VulkanCombat#loadClouds). */
    private void place(BoardScene scene) {
        mapY = BoardGeometry.centerY(new Coords(0, scene.height()));
        mapWidth = BoardGeometry.centerX(new Coords(scene.width(), 0));
        mapHeight = -mapY;
        for (int at = 0; at < hexes.length; at++) {
            hexes[at] = HexTile.at((at % SOILS + .5f) / SOILS * mapWidth, mapY + (at / SOILS + .5f) / SOILS * mapHeight,
                  BoardGeometry.width(), BoardGeometry.height(), scene.width(), scene.height());
        }
    }

    private void map(BoardScene scene) {
        var colours = new IdentityHashMap<BoardScene.Tile, Color>();
        Color last = VAPOUR;
        int level = 0;
        for (int at = 0; at < hexes.length; at++) {
            if (hexes[at] >= 0) {
                var tile = scene.tiles().get(hexes[at]);
                last = colours.computeIfAbsent(tile, GpuBlastClouds::soil);
                level = tile.elevation();
            }
            colour[0][at] = last.r;
            colour[1][at] = last.g;
            colour[2][at] = last.b;
            soils.put(4 * at + 3, (byte) Math.clamp(level + 64, 0, 255));
        }
        float across = SOILS * BoardRelief.metres(1) / mapWidth, up = SOILS * BoardRelief.metres(1) / mapHeight;
        for (int half = 0; half < 2; half++) {
            float metres = half == 0 ? 20 : 75;
            for (int c = 0; c < 3; c++) {
                for (int i = 0; i < 2; i++) {
                    mix(colour[c], 1, SOILS, Math.max(1, Math.round(metres * across)));
                    mix(colour[c], SOILS, 1, Math.max(1, Math.round(metres * up)));
                }
                for (int at = 0; at < SOILS * SOILS; at++) { wanted[3 * (half * SOILS * SOILS + at) + c] = colour[c][at]; }
            }
        }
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
    int pack(List<Cloud> clouds, List<GpuLavaLighting.Source> fires, boolean withDust, BoardAtmosphere.Lighting light, BoardAtmosphere.Settings sky, float windSeconds, float[] out, BoundingBox bounds) {
        Vector3 sun = light.direction();
        put(out, 16, -sun.x, -sun.y, -sun.z, BoardGeometry.level());
        // The colours of the clouds are set for a day. At night the view opens up for the ground, and has to for them too.
        float eye = Math.max(1, light.exposure(sky.exposure()) / 1.4f);
        Color direct = light.direct(), above = light.ambient(), ground = light.groundLight();
        put(out, 20, direct.r * eye, direct.g * eye, direct.b * eye, 1 / BoardRelief.metres(1));
        if (withDust && airless) { clouds = withRays(clouds); }
        // Until the rest has loaded, a larger blast shows its flash and light alone.
        if (!all) { clouds = clouds.stream().filter(one -> one.flow.small() || one.flow == Flow.CURTAIN || one.flow == Flow.CARPET).toList(); }
        int count = Math.min(FLOWING, clouds.size());
        bomblets = 0;
        var fire = fires.stream().max(Comparator.comparingDouble(GpuLavaLighting.Source::power)).orElse(null);
        if (fire == null) { put(out, 36, 0, 0, 0, 1e6f); }
        else {
            put(out, 36, fire.position().x, fire.position().y, fire.position().z, 1 / fire.size());
            put(out, 40, fire.color().x, fire.color().y, fire.color().z, fire.power());
        }
        put(out, 32, 0, mapY, 1 / mapWidth, 1 / mapHeight);
        put(out, 28, ground.r * .2f * eye, ground.g * .18f * eye, ground.b * .13f * eye, 0);
        var wind = sky.effects().windVector(new Vector3());
        int small = 0, flat = 0;
        boolean tall = false;
        bounds.inf();
        for (int i = 0; i < count; i++) {
            var cloud = clouds.get(i);
            if (cloud.flow == Flow.CARPET) { flat = carpet(cloud, flat, wind, i, out, bounds); continue; }
            var recording = runs.get(cloud.flow.first + (int) (cloud.flow.several * GpuArtilleryBlast.random(cloud.seed, 3)));
            var run = recording.moments;
            int k = 0;
            while (k < run.size() - 2 && run.get(k + 1).time <= cloud.seconds) { k++; }
            var a = run.get(k);
            var b = run.get(k + 1);
            float share = Math.clamp((cloud.seconds - a.time) / (b.time - a.time), 0, 1);
            float half = a.half + share * (b.half - a.half), height = a.height + share * (b.height - a.height);
            int at = HEADER + i * FLOATS;
            float turn = GpuArtilleryBlast.random(cloud.seed, 1) * 6.2832f;
            boolean shell = cloud.flow == Flow.SHELL, wreck = cloud.flow == Flow.WRECK, falls = cloud.flow.falls(), low = cloud.flow.small();
            // Thrown earth is all but solid, the dust that stays of it a veil that spreads, sinks and thins.
            float veil = shell ? Math.clamp((cloud.seconds - 1) / 4, 0, 1) : 0, wide = 1 + .8f * veil * veil * (3 - 2 * veil) + .6f * cloud.gone * (low ? 1 : 0);
            put(out, at, cloud.foot.x, cloud.foot.y, cloud.foot.z, 1 / (cloud.scale * wide));
            // Lobes of low dust run ahead of the recorded rim.
            if (cloud.flow == Flow.FRONT || cloud.flow == Flow.CURTAIN) { half *= 1.2f; }
            put(out, at + 4, half, height, (float) Math.cos(turn), (float) Math.sin(turn));
            // The first front lies flat on the bottom of the live volumes, further ones in a stack above its far corner. The first
            // strike's cloud stands on it, small ones beside that.
            int kinds = cloud.flow.kind;
            if (cloud.flow == Flow.FRONT && flat == 0) { flat++; put(out, at + 8, 0, 0, 0, kinds); put(out, at + 12, 192, 192, 24, 0); }
            else if (cloud.flow == Flow.FRONT && flat <= 5) { put(out, at + 8, 0, 128, 24 * flat++, kinds); put(out, at + 12, 128, 128, 24, 0); }
            else if (cloud.flow != Flow.FRONT && !low && !tall) { tall = true; put(out, at + 8, 0, 0, 24, kinds); put(out, at + 12, 96, 96, 96, 0); }
            else {
                put(out, at + 8, 128 + (small & 1) * 64, (small >> 1 & 1) * 64, 24 + (small >> 2) * 64, kinds);
                put(out, at + 12, 64, 64, 64, 0);
                small++;
            }
            out[at + 15] = GpuArtilleryBlast.random(cloud.seed, 2);
            put(out, at + 16, recording.cells, recording.deep, recording.row, recording.first + k);
            put(out, at + 20, recording.place(k) - skipped, recording.place(k + 1) - skipped, share, cloud.seconds - a.time);
            put(out, at + 24, a.half, a.height, b.half, b.height);
            put(out, at + 28, a.speed, b.speed, Math.max(0, b.time - cloud.seconds), cloud.tall / (wide * wide));
            // Metres a second at the cloud's top, 14 in a full wind; a small low one half that.
            float push = (low ? 7 : 14) * wind.z * cloud.seconds * (1 + 2 * cloud.gone * cloud.gone);
            put(out, at + 32, wind.x * push / wide, wind.y * push / wide, low ? 25 : 300, cloud.opacity);
            // An old front does not crumble into flakes, it gets thin.
            boolean front = cloud.flow == Flow.FRONT;
            float old = front ? Math.clamp((cloud.seconds - 2.5f) / 5, 0, 1) : 0, metre = BoardRelief.metres(1);
            // A front much larger than the recorded one still breaks up into lumps of a human measure.
            float finer = front ? (float) Math.pow(Math.max(1, cloud.scale / metre), .75) : 1;
            // Burning fuel boils in lumps of a few metres, a wide sheet of it in many more of them.
            float size = cloud.scale / metre, died = 0;
            if (cloud.flow == Flow.FUEL) {
                // A large fire dies down sooner on its clock: more of it is seen at once.
                died = Math.clamp((cloud.seconds - 3.3f + 1.2f * Math.clamp((size - .7f) / .7f, 0, 1)) / 1.6f, 0, 1);
                finer = 1.25f + .95f * Math.clamp((size - .3f) / .7f, 0, 1) * (1 - .5f * died);
            }
            else if (wreck) { died = Math.clamp((cloud.seconds - .9f) / 1.6f, 0, 1); }
            // The dust of a collapse is one thick mass at first and tears into rags as it thins.
            float torn = falls ? Math.clamp((cloud.seconds - 3) / 5, .001f, 1) : 1;
            put(out, at + 48, died * died * (3 - 2 * died), shell ? GpuArtilleryBlast.burning(size) : torn, cloud.seconds, 0);
            if (shell) { put(out, at + 36, (1.6f - 1.15f * veil * veil * (3 - 2 * veil)) / (1 + 3 * veil * Math.max(0, size / 1.35f - 1)), 1 - .25f * veil, wide / 13f * (float) Math.sqrt(Math.max(1, size / 1.35f)), .5f * (2 - cloud.opacity)); }
            // Recorded life size: each metre of it is thicker, and its lumps are smaller.
            else if (low) { put(out, at + 36, (cloud.flow == Flow.TOWER ? .6f / Math.max(1, size) : falls ? .45f : .8f) / wide, .8f, (falls ? 1.9f * (float) Math.pow(Math.max(1, size), .6) : 2.1f) / 64, (wreck ? .8f : 1.1f) * (2 - cloud.opacity)); }
            else { put(out, at + 36, (front && cloud.hot > 0 ? .07f : .16f) * (1 - .69f * old), .85f - .5f * old, finer / 64, (front ? 7 : 3.6f) * (2 - cloud.opacity)); }
            put(out, at + 40, cloud.vapour.r, cloud.vapour.g, cloud.vapour.b, cloud.hot);
            if (front) {
                float area = GpuArtilleryBlast.RECORDED_AREA, closed = 1 - Math.clamp((cloud.seconds - 2.4f) / 3.5f, 0, 1);
                put(out, at + 40, GpuArtilleryBlast.shockReach(cloud.seconds, area * metre) / metre, closed * closed * (3 - 2 * closed),
                      .3f + .55f * Math.clamp((cloud.seconds - 1) / 2.5f, 0, 1), cloud.hot);
            }
            // A curtain of thrown earth has no sheet under it; its streaks follow from its clock.
            else if (cloud.flow == Flow.CURTAIN) { put(out, at + 40, Math.max(.2f, cloud.seconds), 0, 0, 0); }
            // A collapse has neither a flash nor jets, which a shell's first four seconds show.
            else if (shell || falls) { put(out, at + 40, cloud.seconds + (falls ? 4 : 0), falls ? .35f : 0, 0, cloud.hot); }
            // What the fire has sucked up through its stem, and what falls out of it again, is darker than the dust of the streets.
            if (falls) { put(out, at + 44, cloud.vapour.r, cloud.vapour.g, cloud.vapour.b, cloud.dark); }
            else if (shell) { put(out, at + 44, .086f, .067f, .038f, cloud.dark); }
            else { put(out, at + 44, .13f, .105f, .085f, cloud.dark); }
            float reach = half * 1.415f * cloud.scale * wide, lean = 1.6f * 1.45f * push * cloud.scale;
            bounds.ext(cloud.foot.x - reach + Math.min(0, wind.x * lean), cloud.foot.y - reach + Math.min(0, wind.y * lean), cloud.foot.z);
            bounds.ext(cloud.foot.x + reach + Math.max(0, wind.x * lean), cloud.foot.y + reach + Math.max(0, wind.y * lean),
                  cloud.foot.z + height * cloud.scale * cloud.tall);
        }
        if (withDust && !airless) { count = pack(count, wind, sky, windSeconds, out, bounds); }
        put(out, 24, above.r * eye, above.g * eye, above.b * eye, count);
        return count;
    }

    /** The dust and earth of a round's bomblets, worked out from where and when they come down (smoke-fill.glsl), in a flat slot of its own. */
    private int carpet(Cloud cloud, int flat, Vector3 wind, int index, float[] out, BoundingBox bounds) {
        int at = HEADER + index * FLOATS, many = Math.min(cloud.bomblets.length / 4, BOMBLETS - bomblets), slot = Math.clamp(flat, 1, 5);
        System.arraycopy(cloud.bomblets, 0, out, LIST + 4 * bomblets, 4 * many);
        float half = 0, height = 15, push = 2.2f * wind.z * cloud.seconds;
        for (int i = 0; i < many; i++) { half = Math.max(half, Math.max(Math.abs(cloud.bomblets[4 * i]), Math.abs(cloud.bomblets[4 * i + 1]))); }
        half += 15;
        put(out, at, cloud.foot.x, cloud.foot.y, cloud.foot.z, 1 / cloud.scale);
        put(out, at + 4, half, height, 1, 0);
        put(out, at + 8, 0, 128, 24 * slot, cloud.flow.kind);
        put(out, at + 12, 128, 128, 24, GpuArtilleryBlast.random(cloud.seed, 2));
        put(out, at + 16, bomblets, many, airless ? 0 : .45f, 0);
        put(out, at + 20, 0, 0, 0, 0);
        put(out, at + 24, 1, 1, 1, 1);
        put(out, at + 28, 0, 0, 0, 1);
        // All of it drifts alike: drawn out between the ground and its top, so low a sheet would show combed streaks.
        put(out, at + 32, wind.x * push, wind.y * push, .6f, cloud.opacity);
        put(out, at + 36, .5f, .8f, 1 / 13f, .5f * (2 - cloud.opacity));
        put(out, at + 40, cloud.seconds, 0, 0, cloud.hot);
        put(out, at + 44, .115f, .092f, .054f, cloud.dark);
        bomblets += many;
        float reach = half * cloud.scale, lean = 1.6f * 1.45f * push * cloud.scale;
        bounds.ext(cloud.foot.x - reach + Math.min(0, wind.x * lean), cloud.foot.y - reach + Math.min(0, wind.y * lean), cloud.foot.z - BoardGeometry.level());
        bounds.ext(cloud.foot.x + reach + Math.max(0, wind.x * lean), cloud.foot.y + reach + Math.max(0, wind.y * lean), cloud.foot.z + height * cloud.scale + BoardGeometry.level());
        return slot + 1;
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
            put(out, at + 8, 0, 0, 0, 5);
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
            put(out, at + 48, 0, 1, seconds % 3600, 0);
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
