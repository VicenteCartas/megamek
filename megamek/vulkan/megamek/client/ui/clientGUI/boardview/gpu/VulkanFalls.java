/* Copyright (C) 2026 The MegaMek Team. SPDX-License-Identifier: GPL-3.0-or-later */
package megamek.client.ui.clientGUI.boardview.gpu;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;

import megamek.client.ui.clientGUI.boardview.gpu.VulkanFallClock.Key;
import megamek.common.board.Coords;
import megamek.common.board.HexStructure;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.megamek.render.FloatArray;
import org.megamek.render.InstancePass;
import org.megamek.render.IntArray;
import org.megamek.render.math.BoundingBox;
import org.megamek.render.math.Color;
import org.megamek.render.math.Matrix4;
import org.megamek.render.math.Vector3;
import org.megamek.render.vulkan.VulkanIndexedBatch;

/** The installed board supplies the exact placements. The next board owns the transient draws until they settle. */
final class VulkanFalls {
    private static final int STRIDE = InstancePass.INSTANCE_FLOATS;
    private static final float[] HIDDEN = new float[STRIDE];
    /** How long the dust of a collapse is seen, and how far from its middle the recorded one's walls stood, in metres. */
    private static final float DUST_SECONDS = 4.25f, RECORDED_REACH = 13;
    /** Clouds that rise a second apart are not put together sooner than those so far from each other. */
    private static final float SECOND_APART = BoardRelief.metres(100);
    private static final int SHARED_IN_PAIRS = 32;
    private enum Power { UNCHANGED, UNTIL_IMPACT, OFF }
    private record Part(VulkanModel model, Matrix4 pose, int paint, Power power, Rest rest) {
        Part(VulkanModel model, Matrix4 pose, int paint, Power power) { this(model, pose, paint, power, new Rest()); }
    }

    /** What stands beneath a point: how high, and the structure whose top it is, null for the ground. */
    private record Support(float z, Key structure) { }

    /**
     * Where a piece of a deck comes down: on a roof, on another hex's deck or on the ground. What holds it there can fall
     * later, and it goes down with that. This stays with the piece from one board to the next.
     */
    private static final class Rest {
        VulkanFallClock.Start event;
        /** The height it falls to, and what it lies on by now. */
        float floor;
        Support on;
        /** When and how far it goes down since what held it fell, after it went down {@code sunk} before. */
        double dropped;
        float depth, sunk;
    }
    private record Moving(List<Part> pieces, boolean span, int treeOrder, Color dust) { }

    /** No reference to the old device, texture atlas, complete scene batch or a speculative loader result. */
    record Source(BoardScene scene, Map<Coords, BoardBridge.Shape> bridges, Map<Key, List<Part>> standing,
          Map<Key, Moving> moving) { }

    private final Map<Key, List<Part>> standing = new HashMap<>();
    private final Map<Key, Site> sites = new LinkedHashMap<>();
    private final Set<VulkanModel> rubble = Collections.newSetFromMap(new IdentityHashMap<>());
    private final List<Pile> piles = new ArrayList<>();
    private final List<Body> bodies = new ArrayList<>();
    private final Matrix4 pose = new Matrix4();
    private final List<Cloud> clouds = new ArrayList<>();
    private int firstInstance;
    private float[] records;
    private VulkanFallClock clock;
    private double last = Double.NaN, installed = Double.NaN;
    private boolean dusty, retire, regroup;
    private float gravity;
    private BoardScene scene;
    private Set<HexStructure> armed = Set.of();
    private Map<Coords, BoardBridge.Shape> decks = Map.of();

    /**
     * The board draws the {@code armed} structures as ever, and keeps their pieces beside them: what is coming down soon
     * falls in place then, without waiting for the terrain.
     */
    void capture(BoardScene scene, Set<HexStructure> armed) {
        this.scene = scene;
        this.armed = armed;
    }

    Set<HexStructure> armed() { return armed; }

    /** Whether the structure falls in place. */
    boolean falls(HexStructure structure) { return armed.contains(structure) && sites.containsKey(new Key(structure)); }

    /** Marks an instance of a structure that this board draws until its pieces take its place: 1 the building, 2 the deck; else 0. */
    int tag(Coords at, BoardScene.Feature feature) {
        if (armed.isEmpty() || feature == null) { return 0; }
        return armed(at, feature, false) ? 1 : armed(at, feature, true) ? 2 : 0;
    }

    private boolean armed(Coords at, BoardScene.Feature feature, boolean deck) {
        return structure(feature, deck) && armed.contains(new HexStructure(at, scene.boardId(), deck));
    }

    /** A bridge's span is no placement ({@link VulkanBridgeFall}), only the rail on it. */
    private static boolean structure(BoardScene.Feature feature, boolean deck) {
        return VulkanFallClock.part(feature, deck) && !"bridge".equals(feature.asset());
    }

    void structure(Coords at, BoardScene.Feature feature, VulkanModel model, Matrix4 pose, int mask, int paint,
          BitSet unpowered) {
        if (scene == null || feature == null || model == null) { return; }
        if (feature.rubble()) {
            rubble.add(model);
            return;
        }
        if (mask != 0 && (mask & VulkanLod.display(VulkanLod.MIDDLE)) == 0) { return; }
        boolean deck = structure(feature, true);
        if (deck || structure(feature, false)) {
            var power = feature.kind() != BoardScene.FeatureKind.BUILDING && !GpuAuthoredBuilding.share(feature) ? Power.UNCHANGED
                  : unpowered.get(scene.index(at)) ? Power.OFF : Power.UNTIL_IMPACT;
            keep(new Key(at, deck, null), model, pose, paint, power);
        } else if (BoardFeatures.cover(feature)) {
            keep(new Key(at, feature), model, pose, paint, Power.UNCHANGED);
        }
    }

    void tree(Coords at, BoardScene.Feature feature, VulkanModel[] levels, Matrix4 pose) {
        if (scene == null || feature == null || !BoardFeatures.cover(feature)) { return; }
        var model = levels.length > 1 && !levels[1].impostor() ? levels[1] : levels[0];
        keep(new Key(at, feature), model, pose, 0xffffff, Power.UNCHANGED);
    }

    private void keep(Key key, VulkanModel model, Matrix4 pose, int paint, Power power) {
        standing.computeIfAbsent(key, ignored -> new ArrayList<>()).add(new Part(model, new Matrix4(pose), paint, power));
    }

    Source source(Map<Coords, BoardBridge.Shape> bridges) {
        if (scene == null) { return null; }
        var active = new HashMap<Key, Moving>();
        for (var site : sites.values()) {
            // Until its first frame, a board has not looked up what it carries on from the last one.
            if (site.event == null ? Double.isNaN(installed) && !standing.containsKey(site.key)
                  : !site.finished || site.dust(clock.seconds())) {
                active.put(site.key, new Moving(site.parts, site.span, site.treeOrder, site.colour));
            }
        }
        return new Source(scene, bridges, standing, active);
    }

    private static final class Site {
        final Key key;
        List<Part> parts;
        final float roof, reach;
        final boolean span;
        /** Of the dust it turns to. */
        final Color colour;
        /** Its ground, and the water over it: not a number without. */
        final float ground, water;
        float floor, dustHeight;
        boolean wet;
        /** Whether a deck comes down on what stands beneath it, not on the ground. */
        boolean held;
        final float[] motion = new float[FallForm.MOTION_FLOATS];
        final BoundingBox pivots = new BoundingBox().inf();
        /** Where an armed board draws the structure whole, with its panes and at every level of detail. */
        final IntArray whole = new IntArray(0);
        VulkanFallClock.Start event;
        float earliest;
        boolean finished, joined;
        int treeOrder;

        Site(BoardScene scene, Key key, List<Part> parts, boolean span, Color colour) {
            this.key = key;
            this.colour = colour;
            this.parts = parts;
            this.span = span;
            var box = new BoundingBox().inf();
            for (var part : parts) { box.ext(part.model().box(), part.pose()); }
            var tile = scene.tile(key.at());
            water = tile.water() && !tile.frozen() ? BoardGeometry.waterZ(tile) : Float.NaN;
            ground = key.deck() ? BoardGeometry.groundZ(tile) : Math.min(BoardGeometry.groundZ(tile), box.min.z);
            roof = box.max.z;
            // The mast that a surface carries reaches far over other hexes. The dust is of its own hex.
            reach = key.deck() && !span ? BoardGeometry.height() * .5f : Math.max(1, Math.max(box.getWidth(), box.getHeight()) * .5f);
        }

        /** {@code beneath}: what stands under a deck, null under what stands on the ground itself. */
        void start(float gravity, Support beneath) {
            held = beneath != null && beneath.structure() != null;
            floor = held ? beneath.z() : ground;
            wet = !held && Float.isFinite(water);
            dustHeight = wet ? water : floor;
            Arrays.fill(motion, 0);
            event.fill(motion, key, floor, roof, gravity);
            // Bound the first contact using the same local wave time as FallForm. A blast can reach the
            // near side of a building before the hex centre, even with a negative local playback time.
            float x = motion[9], y = motion[10];
            float dx = x - Math.clamp(x, pivots.min.x, pivots.max.x);
            float dy = y - Math.clamp(y, pivots.min.y, pivots.max.y);
            earliest = FallForm.arrival(motion, (float) Math.hypot(dx, dy));
        }

        boolean dust(double time) {
            return event != null && key.tree() == null && time >= event.time()
                  && time - event.time() < DUST_SECONDS + FallForm.RELEASE_SPAN;
        }
    }

    private static final class Body {
        final Site site;
        final Part part;
        final FallForm flight = new FallForm();
        VulkanFallClock.Start started;
        boolean tree;

        Body(Site site, Part part) {
            this.site = site;
            this.part = part;
            flight.place(part.pose(), part.model().box());
            site.pivots.ext(flight.centre);
            // Living trees hinge at the root, while shattered trunks fly from their centres.
            if (site.key.tree() != null) {
                float[] m = part.pose().val;
                site.pivots.ext(m[Matrix4.M03], m[Matrix4.M13], m[Matrix4.M23]);
            }
        }
    }

    /** Runs on the loader. A cancelled job may read these immutable inputs but never consumes a playback event. */
    void prepare(Source old, Map<Coords, BoardBridge.Shape> bridges, GpuAssets assets,
          BiConsumer<VulkanModel, FloatArray> append) {
        if (scene == null) { return; }
        for (var structure : armed) {
            var key = new Key(structure);
            var parts = standing.get(key);
            if (parts != null) { sites.put(key, new Site(scene, key, parts, false, dust(scene, key))); }
        }
        if (old != null && TerrainEdits.sameBoard(old.scene(), scene) && old.scene().environment() == scene.environment()) {
            fallen(old, bridges, assets);
        }
        if (sites.isEmpty()) { return; }
        decks = bridges;

        int count = 0;
        for (var site : sites.values()) {
            var moving = moving(old, site.key);
            if (moving == null) { count += site.parts.size(); }
            if (site.key.tree() != null) {
                // A carried tree no longer appears among the standing features on its tile.
                site.treeOrder = moving != null ? moving.treeOrder()
                      : old.scene().tile(site.key.at()).features().indexOf(site.key.tree());
            }
        }
        // The source is already split at modular seams. Spend additional cuts on smaller events.
        int cuts = count < 160 ? 3 : count < 750 ? 2 : count < 2400 ? 1 : 0;
        var pieces = new IdentityHashMap<VulkanModel, List<VulkanModel>>();
        var groups = new LinkedHashMap<VulkanModel, List<Body>>();
        // Keep equal-depth building faces in their draw order. Collect foliage last in board order so
        // hash buckets cannot scatter its blended pass among the opaque fragments.
        var ordered = new ArrayList<>(sites.values());
        ordered.sort(Comparator.comparingInt((Site s) -> s.key.tree() == null ? -1 : scene.index(s.key.at()))
              .thenComparingInt(s -> s.treeOrder));
        for (var site : ordered) {
            // A second terrain change must not fracture a moving wall a second time or change its pivot.
            if (moving(old, site.key) == null) {
                var parts = new ArrayList<Part>();
                for (var part : site.parts) {
                    var split = pieces.computeIfAbsent(part.model(), model -> VulkanBreakup.cut(model,
                          site.key.tree() == null ? Math.max(cuts, corners(part)) : Math.min(cuts, 1)));
                    for (var piece : split) {
                        parts.add(new Part(piece, part.pose(), part.paint(), part.power()));
                    }
                }
                site.parts = parts;
            }
            for (var part : site.parts) {
                groups.computeIfAbsent(part.model(), ignored -> new ArrayList<>()).add(new Body(site, part));
            }
        }
        // One contiguous update for every piece in this revision, regardless of city size.
        groups.forEach((model, group) -> {
            bodies.addAll(group);
            var initial = new FloatArray(STRIDE * group.size());
            initial.setSize(STRIDE * group.size());
            append.accept(model, initial);
        });
        records = new float[bodies.size() * STRIDE];
    }

    /** However many fall, a storey comes apart into its corners: as one box it would stand there again. */
    private static int corners(Part part) {
        float[] m = part.pose().val;
        float wide = (float) Math.hypot(m[Matrix4.M00], m[Matrix4.M10]);
        var box = part.model().box();
        return FallForm.storeys(wide * box.getWidth(), wide * box.getHeight(), Math.abs(m[Matrix4.M22]) * box.getDepth()) ? 2 : 0;
    }

    /** Of brick, of wood with its plaster, or of concrete, as what stood there on {@code before} was built. */
    private static Color dust(BoardScene before, Key key) {
        return key.deck() ? GpuBlastClouds.MASONRY : switch (BoardScene.Ruin.building(before.tile(key.at()).cover().structure())) {
            case TIMBER -> GpuBlastClouds.TIMBER;
            case MASONRY -> GpuBlastClouds.BRICK;
            default -> GpuBlastClouds.MASONRY;
        };
    }

    private static Moving moving(Source old, Key key) { return old == null ? null : old.moving().get(key); }

    /** What the installed board still has and this one no longer: its pieces in motion, and its structures and trees. */
    private void fallen(Source old, Map<Coords, BoardBridge.Shape> bridges, GpuAssets assets) {
        old.moving().forEach((key, moving) -> {
            if (!standing.containsKey(key)) {
                sites.put(key, new Site(scene, key, moving.pieces(), moving.span(), moving.dust()));
            }
        });
        old.standing().forEach((key, parts) -> {
            // One that falls in place is still among the standing. Its pieces go on.
            if (!standing.containsKey(key)) { sites.putIfAbsent(key, new Site(scene, key, parts, false, dust(old.scene(), key))); }
        });
        old.bridges().forEach((at, shape) -> {
            var before = BoardBridge.feature(old.scene().tile(at));
            var next = BoardBridge.feature(scene.tile(at));
            if (before == null || before.ruined() || next != null && !next.ruined()) { return; }
            var span = VulkanBridgeFall.span(old.scene(), at, shape, bridges.get(at), assets);
            var key = new Key(at, true, null);
            // The on-deck rail or maglev beam is a separate placement. A span need not have piers.
            var parts = new ArrayList<>(old.standing().getOrDefault(key, List.of()));
            if (span != null) { parts.add(new Part(span, new Matrix4(), 0xffffff, Power.UNCHANGED)); }
            if (!parts.isEmpty()) { sites.put(key, new Site(scene, key, parts, true, dust(old.scene(), key))); }
        });
    }

    boolean present() { return !bodies.isEmpty(); }
    int pieces() { return bodies.size(); }
    void first(int instance) {
        firstInstance = instance;
        rubble.clear();
    }

    /** One update per affected run, including its other LODs. Never move neighbouring intact ruins. */
    void rubble(VulkanModel model, FloatArray run, int first) {
        if (!present() || !rubble.contains(model)) { return; }
        int start = 0;
        for (int i = 0; i <= run.size; i += STRIDE) {
            if (i != run.size && collapsed(run.items, i) != null) { continue; }
            if (start < i) { piles.add(new Pile(first + start / STRIDE, model, Arrays.copyOfRange(run.items, start, i))); }
            start = i + STRIDE;
        }
    }

    /** Find the armed structures by the packer's tag, as a cutaway does its buildings, and consume it. */
    void index(FloatArray instances, int first) {
        for (int at = first; !armed.isEmpty() && at < instances.size; at += STRIDE) {
            int tag = (int) instances.items[at + 9];
            if (tag == 0) { continue; }
            instances.items[at + 9] = 0;
            var site = sites.get(new Key(owner(instances.items, at), tag == 2, null));
            if (site != null) { site.whole.add(at / STRIDE); }
        }
    }

    private Coords owner(float[] records, int offset) { return scene.tiles().get((int) records[offset + 13] - 1).coords(); }

    /** What the rubble there is left of: the building, or else the deck. */
    private Site collapsed(float[] records, int offset) {
        var at = owner(records, offset);
        var building = sites.get(new Key(at, null));
        return building != null ? building : sites.get(new Key(at, true, null));
    }

    private final class Pile {
        final int first;
        final Site[] locations;
        final float[] poses, heights, depths;

        Pile(int first, VulkanModel model, float[] poses) {
            this.first = first;
            this.poses = poses;
            locations = new Site[poses.length / STRIDE];
            heights = new float[locations.length];
            depths = new float[locations.length];
            for (int i = 0, p = 0; i < locations.length; i++, p += STRIDE) {
                locations[i] = collapsed(poses, p);
                heights[i] = poses[p + 2];
                depths[i] = model.box().getDepth() * Math.abs(poses[p + 6]) + .25f * BoardGeometry.level();
                // These are the packer's temporary editor and cutaway flags.
                Arrays.fill(poses, p + 8, p + 12, 0);
            }
        }

        void apply(VkCommandBuffer cmd, VulkanIndexedBatch batch, double now) {
            boolean changed = false;
            for (int i = 0; i < locations.length; i++) {
                var start = locations[i].event;
                float height = heights[i];
                if (start != null) {
                    float t = (float) (now - start.time()) - FallForm.RISE_DELAY;
                    float rise = Math.clamp(t / FallForm.RISE_SECONDS, 0, 1);
                    height -= depths[i] * (1 - rise * rise * (3 - 2 * rise));
                }
                int z = i * STRIDE + 2;
                changed |= height != poses[z];
                poses[z] = height;
            }
            if (changed) { batch.updateInstances(cmd, first, poses); }
        }
    }

    void track(VulkanFallClock clock, float gravity) {
        this.clock = clock;
        this.gravity = gravity * FallForm.GRAVITY;
    }

    boolean apply(VkCommandBuffer cmd, VulkanIndexedBatch batch, VulkanCutaways cutaways) {
        if (clock == null || !present()) { return false; }
        boolean changed = sample();
        for (var structure : armed) {
            var site = stands(new Key(structure)) ? null : sites.get(new Key(structure));
            if (site == null || site.whole.isEmpty()) { continue; }
            // Its pieces stand in its place from here on.
            batch.beginUpdates(cmd);
            for (int i = 0; i < site.whole.size; i++) { batch.updateInstances(cmd, site.whole.get(i), HIDDEN); }
            batch.endUpdates(cmd);
            cutaways.remove(structure.coords(), site.whole);
            site.whole.clear();
            changed = true;
        }
        if (changed) {
            batch.beginUpdates(cmd);
            batch.updateInstances(cmd, firstInstance, records);
            for (var pile : piles) { pile.apply(cmd, batch, last); }
            batch.endUpdates(cmd);
        }
        if (retire) {
            // The device's source has been zeroed. Release the cut models and old placements now even
            // when the player spends the rest of the game on this terrain revision.
            sites.clear();
            bodies.clear();
            piles.clear();
            clouds.clear();
            records = null;
        }
        return changed;
    }

    /** A single scratch pose and the original mesh-space box suffice, including for a mirrored building module. */
    private boolean sample() {
        double now = clock.seconds();
        if (Double.isNaN(installed)) { installed = now; }
        boolean changed = false, contacts = false, moving = false, waiting = false;
        dusty = false;
        for (var site : sites.values()) {
            var event = clock.get(site.key);
            if (event != site.event) {
                site.event = event;
                site.finished = event == null;
                contacts = changed = true;
                if (event != null) { site.start(gravity, site.key.deck() ? beneath(site) : null); }
            }
            dusty |= site.dust(now);
            waiting |= event == null && !site.whole.isEmpty();
            if (site.finished || event == null) { continue; }
            // A phase can last minutes. Its settled pieces need neither pose uploads nor shadow refreshes.
            changed |= now != last && (Double.isFinite(event.cleared()) || last - event.time() < FallForm.MAX_DURATION);
            if (now - event.time() >= site.motion[8] + FallForm.SINK_SECONDS) { site.finished = true; }
            moving |= !site.finished;
        }
        regroup |= contacts;
        retire = !moving && !waiting && !dusty && (changed || Double.isFinite(last) || now - installed > FallForm.MAX_DURATION);
        if (!changed) { return false; }
        last = now;
        int offset = 0;
        for (var body : bodies) {
            var site = body.site;
            if (site.finished || site.event == null) {
                Arrays.fill(records, offset, offset + STRIDE, 0);
            } else {
                move(body, offset, (float) (now - site.event.time()));
            }
            offset += STRIDE;
        }
        return true;
    }

    /** Whether the structure is up as this board is shown: nothing has brought it down since the board was built. */
    private boolean stands(Key key) {
        return clock.get(key) == null && !clock.condemned(new HexStructure(key.at(), scene.boardId(), key.deck()));
    }

    private Support beneath(Site site) {
        return beneath(BoardGeometry.centerX(site.key.at()), BoardGeometry.centerY(site.key.at()), site.roof, site.ground);
    }

    /** The highest of what stands beneath the point: the hex's deck, its roof, its ground. {@code ground}: where the point is off the board. */
    private Support beneath(float x, float y, float z, float ground) {
        var tile = BoardGeometry.tile(scene, x, y);
        if (tile == null) { return new Support(ground, null); }
        for (boolean deck : new boolean[] { true, false }) {
            var key = new Key(tile.coords(), deck, null);
            if (!BoardScene.TileTransition.structure(tile, deck) || !stands(key)) { continue; }
            float top = deck ? BoardBridge.drawnTop(decks.get(tile.coords()), tile, x, y)
                  : (tile.elevation() + tile.cover().height()) * BoardGeometry.level();
            if (Float.isFinite(top) && top <= z) { return new Support(top, key); }
        }
        return new Support(Math.min(z, BoardGeometry.groundZ(tile)), null);
    }

    /** What the deck's piece comes down on at its place, kept once it has begun to fall. */
    private float floor(Body body, float x, float y) {
        var rest = body.part.rest();
        if (rest.event == null || rest.event.time() != body.site.event.time()) {
            rest.on = beneath(x, y, body.flight.centre.z, body.site.ground);
            rest.floor = rest.on.z();
            rest.sunk = rest.depth = 0;
        }
        return rest.floor;
    }

    /** How far the deck's piece has gone down since what it came down on fell itself. */
    private float sunk(Body body) {
        var rest = body.part.rest();
        rest.event = body.site.event;
        if (rest.on.structure() != null && !stands(rest.on.structure())) {
            var event = clock.get(rest.on.structure());
            var next = beneath(body.flight.position.x, body.flight.position.y, rest.on.z(), body.site.ground);
            rest.sunk += rest.depth;
            rest.dropped = event == null ? clock.seconds() : event.time();
            rest.depth = rest.on.z() - next.z();
            rest.on = next;
        }
        return rest.sunk + FallForm.sag(rest.depth, gravity, (float) (clock.seconds() - rest.dropped));
    }

    private void move(Body body, int offset, float time) {
        var site = body.site;
        var part = body.part;
        var motion = body.flight;
        // Spread the throws over the advancing front, even when the entire district arrived in one revision.
        if (body.started != site.event && time > site.earliest) {
            body.started = site.event;
            boolean uprooted = body.tree;
            body.tree = site.key.tree() != null && ((int) site.motion[1] & FallForm.BURST) == 0;
            if (body.tree) {
                motion.uproot(site.motion, part.pose());
            } else {
                motion.board(gravity, scene.width(), scene.height());
                // A different playback contact may shatter a tree previously hinged at its root.
                if (uprooted) { motion.place(part.pose(), part.model().box()); }
                motion.start(site.motion, site.key.deck() ? (x, y) -> floor(body, x, y) : null);
            }
        }
        var placement = part.pose();
        if (body.started == site.event && (body.tree ? motion.topple(time) : motion.at(time))) {
            if (site.key.deck()) { motion.position.z -= sunk(body); }
            pose.setToTranslation(motion.position).rotate(motion.turn).scale(motion.scale, motion.scale, motion.scale * motion.upright)
                  .translate(-motion.centre.x, -motion.centre.y, -motion.centre.z).mul(part.pose());
            placement = pose;
        }
        records[offset + 12] = part.paint() - (1 << 24);
        records[offset + 13] = VulkanScene.id(scene, site.key.at());
        // Falling instances have no LOD group. Keep prior outages even before the wave reaches this hex.
        records[offset + 15] = part.power() == Power.OFF || part.power() == Power.UNTIL_IMPACT && time >= 0 ? -1 : 0;
        VulkanPlacement.place(records, offset, placement);
    }

    /**
     * The dust of what comes down now, rolling out from under it; spray where that falls into water. Beyond the first few, the
     * clouds of a district are shared, so that a whole one costs no more than a street.
     */
    List<GpuBlastClouds.Cloud> clouds(BoardAtmosphere.Settings sky) {
        if (regroup) { groupDust(); }
        float lifted = dusty ? GpuArtilleryBlast.lifted(sky) : 0;
        var dust = new ArrayList<GpuBlastClouds.Cloud>();
        for (var cloud : clouds) {
            var site = cloud.source();
            float size = cloud.radius() / BoardRelief.metres(RECORDED_REACH);
            boolean tower = cloud.height() > BoardRelief.metres(23) * Math.clamp(size, 1, 2);
            // A tower (over a single hex: four levels and more) and a bridge stand for a moment before they break.
            float age = (float) (clock.seconds() - site.event.time()) - (tower || site.span ? FallForm.RELEASE_SPAN : 0), late = Math.clamp((age - 1.25f) / 3.75f, 0, 1);
            if (lifted <= 0 || age <= 0 || age >= DUST_SECONDS) { continue; }
            // The walls of a tower still shade it at first, and hold most of it back.
            float out = tower ? UnitAttack.smooth(Math.min(1, age / 1.1f)) : 1;
            dust.add(new GpuBlastClouds.Cloud(tower ? GpuBlastClouds.Flow.TOWER : GpuBlastClouds.Flow.COLLAPSE, new Vector3(cloud.x(), cloud.y(), cloud.floor()),
                  age * GpuArtilleryBlast.SECONDS_PER_PLAYBACK / (float) Math.sqrt(Math.max(1, size)), BoardRelief.metres(size), VulkanScene.id(scene, site.key.at()),
                  (site.span ? .45f : 1) * lifted * Math.min(1, 3 * age) * (.1f + .9f * out * out) * (float) Math.exp(-2.4 * late) * GpuArtilleryBlast.fadeOut(1.25f * late, .6f), site.wet ? GpuBlastClouds.SPRAY : site.colour.cpy().mul(.25f + .75f * out),
                  Math.clamp(cloud.height() / (BoardRelief.metres(tower ? 40 : 20) * size), .5f, 1.5f), 0, 1, late));
        }
        return dust;
    }

    private record Cloud(Site source, float x, float y, float floor, float height, float radius) {
        /** One over the footprints of both, as old as the one that rose first: else that would jump. */
        Cloud with(Cloud other) {
            float own = radius * radius, more = other.radius * other.radius, all = own + more;
            return new Cloud(source, (x * own + other.x * more) / all, (y * own + other.y * more) / all, Math.min(floor, other.floor), Math.max(height, other.height),
                  Math.max((float) Math.sqrt(all), .6f * (float) Math.hypot(x - other.x, y - other.y)));
        }
    }

    /** Merge only adjacent footprints with matching contact times, never across a street or a waterline. */
    private void groupDust() {
        regroup = false;
        clouds.clear();
        var starts = new ArrayList<Site>();
        for (var site : sites.values()) {
            site.joined = false;
            if (site.event != null && site.key.tree() == null && clock.seconds() - site.event.time() < DUST_SECONDS) { starts.add(site); }
        }
        starts.sort(Comparator.comparingDouble((Site s) -> s.event.time())
              .thenComparingInt(s -> VulkanScene.id(scene, s.key.at())));
        for (var first : starts) {
            if (first.joined) { continue; }
            first.joined = true;
            float x = first.motion[4], y = first.motion[5], floor = first.dustHeight;
            float height = Math.max(1, first.roof - floor), reach = first.reach;
            int count = 1;
            for (int side = -1; side < 6; side++) {
                var at = side < 0 ? first.key.at() : first.key.at().translated(side);
                boolean beside = false;
                for (boolean deck : new boolean[] { false, true }) {
                    var next = sites.get(new Key(at, deck, null));
                    if (next == null || next.event == null || next.joined || next.wet != first.wet || next.held != first.held
                          || side >= 0 && (first.span || next.span)
                          || next.event.time() - first.event.time() > FallForm.JOIN_SECONDS) { continue; }
                    next.joined = true;
                    floor = Math.min(floor, next.dustHeight);
                    height = Math.max(height, next.roof - next.dustHeight);
                    if (side < 0 || beside) { continue; }
                    beside = true;
                    x += next.motion[4];
                    y += next.motion[5];
                    count++;
                }
            }
            if (count > 1) { reach = BoardGeometry.height() * .5f * (float) Math.sqrt(count); }
            clouds.add(new Cloud(first, x / count, y / count, floor, height, reach));
        }
        // Those of a whole town in one pass for each width of the squares, and the last few two by two: the nearest first.
        for (float side = BoardGeometry.width(); clouds.size() > SHARED_IN_PAIRS; side *= 2) {
            var squares = new LinkedHashMap<List<Integer>, Cloud>();
            for (var cloud : clouds) {
                int apart = (int) (SECOND_APART * cloud.source().event.time() / side);
                squares.merge(List.of((int) (cloud.x() / side), (int) (cloud.y() / side), apart), cloud, Cloud::with);
            }
            clouds.clear();
            clouds.addAll(squares.values());
        }
        while (clouds.size() > FallForm.MAX_CLOUDS) { share(); }
    }

    /** Makes one of the two clouds nearest to each other. */
    private void share() {
        Cloud first = null, second = null;
        float nearest = Float.POSITIVE_INFINITY;
        for (var a : clouds) {
            for (var b : clouds) {
                if (a == b) { continue; }
                float x = a.x() - b.x(), y = a.y() - b.y(), later = SECOND_APART * (float) (a.source().event.time() - b.source().event.time());
                float apart = x * x + y * y + later * later;
                if (apart >= nearest) { continue; }
                nearest = apart;
                first = a;
                second = b;
            }
        }
        clouds.set(clouds.indexOf(first), first.with(second));
        clouds.remove(second);
    }
}
