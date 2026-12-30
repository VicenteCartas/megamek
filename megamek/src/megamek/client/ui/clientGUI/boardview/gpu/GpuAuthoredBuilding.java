/* Copyright (C) 2026 The MegaMek Team. SPDX-License-Identifier: GPL-3.0-or-later */
package megamek.client.ui.clientGUI.boardview.gpu;

import java.awt.BasicStroke;
import java.awt.geom.AffineTransform;
import java.awt.geom.Area;
import java.awt.geom.Line2D;
import java.io.File;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import megamek.common.Configuration;
import megamek.common.board.BoardDecoration;
import megamek.common.board.BuildingInteriors;
import megamek.common.board.BuildingVolumes;
import megamek.common.board.Coords;
import megamek.common.board.HexTile;
import megamek.common.board.TilesetScenery;
import org.megamek.render.math.BoundingBox;
import org.megamek.render.math.Matrix4;
import org.megamek.render.math.Quaternion;
import org.megamek.render.math.Vector3;

/**
 * One authored placement, assembled in full then cut into hex-owned meshes: one of the building and one of the walkable
 * surface over it, each of which can come down by itself. Collapsed neighbours do not change the cut.
 */
final class GpuAuthoredBuilding {
    /**
     * {@code members}: the hexes that share the building itself, those it stood in; none for the share of a surface.
     * {@code decks}: the hexes that share what goes with the surface ({@link BuildingVolumes.Definition#carried}), none for
     * the share of the building. {@code surface}: the walkable surface's levels over the hex's ground, 0 for none.
     */
    record Layout(Coords cell, Coords anchor, BoardDecoration object, double base, int ground, int height,
          BuildingInteriors interiors, List<Coords> members, int boardWidth, int boardHeight, List<Coords> decks, int surface) {
        Layout(Coords cell, Coords anchor, BoardDecoration object, double base, int ground, int height,
              BuildingInteriors interiors, List<Coords> members, int boardWidth, int boardHeight) {
            this(cell, anchor, object, base, ground, height, interiors, members, boardWidth, boardHeight, List.of(), 0);
        }
    }

    /** An authored building's hexes, fallen ones too: those it stood in, and those its surface passes over; how many shares stand. */
    private record Members(List<Coords> building, List<Coords> surface, int shares) { }

    /**
     * Geometry for this hex. Each walking surface includes a separate outline for the solid slab below. {@code deck}: the
     * triangles of the walkable surface over it, for what stands and lies on it; the model itself draws it.
     */
    record Prepared(Layout layout, List<ModelData> levels, List<List<Vector3>> floors, List<List<Vector3>> bodies,
          List<Vector3> roof, BoundingBox localBounds, List<Vector3> deck) {
        /** The surface as a bridge deck's shape on the board, null without one. */
        BoardBridge.Shape shape() {
            if (deck.isEmpty()) { return null; }
            float x = BoardGeometry.centerX(layout.cell()), y = BoardGeometry.centerY(layout.cell()), scale = BoardGeometry.hexScale();
            List<Vector3> points = deck.stream().map(p -> new Vector3(p).scl(scale).add(x, y, 0)).toList();
            List<BoardBridge.Facet> facets = new ArrayList<>();
            for (int i = 0; i < points.size(); i += 3) {
                BoardBridge.triangle(facets, points.get(i), points.get(i + 1), points.get(i + 2), BoardBridge.Part.TOP);
            }
            return BoardBridge.shape(BoardScene.Surface.CONCRETE, layout.ground() + layout.surface(), facets);
        }
    }
    private record Assembly(String asset, List<BuildingVolumes.Module> modules) { }
    private record Placement(Coords anchor, BoardDecoration object, double base, int width, int height) { }
    /** One level of detail: the building itself, what its surface's hexes share, and each mast on it. */
    private record Geometry(ModelData source, GeneratedMesh mesh, GeneratedMesh deck, Map<BuildingVolumes.Solid, GeneratedMesh> masts) { }
    private record Whole(List<Geometry> levels, int shares, List<BuildingVolumes.Solid> solids, List<BuildingVolumes.Solid> surfaces,
          Map<Double, Area> roofs, Map<Double, Area> sections, AtomicInteger sliced) { }
    /**
     * One immutable tile snapshot's buildings by member, the whole placements its workers are cutting, and the layouts it
     * asked for ({@link #SLICES}); never owns GPU resources.
     */
    private record Cached(WeakReference<List<BoardScene.Tile>> tiles, int width, int height,
          Map<String, Members> members, Map<Placement, Whole> placements, java.util.Set<Layout> used) { }
    /**
     * The snapshots in use: a game reads its live tiles, its ground's as made and its original planting's by turns, and
     * route previews compare two. Not every intermediate drag.
     */
    private static final int SNAPSHOTS = 4;
    private static final List<Cached> SCENES = new ArrayList<>();
    /**
     * Every share cut, by its layout, which says all that shapes it: a snapshot that names a layout another one cut
     * takes that cut. Kept while a snapshot in {@link #SCENES} uses the layout.
     */
    private static final Map<Layout, Prepared> SLICES = new ConcurrentHashMap<>();
    private static final GeometryCache<String> FILES = new GeometryCache<>();
    private static final Map<String, List<RigidGlb.NightLight>> LIGHTS = new ConcurrentHashMap<>();
    private static final GeometryCache<Assembly> ASSEMBLIES = new GeometryCache<>();

    static synchronized void reload() { FILES.clear(); LIGHTS.clear(); ASSEMBLIES.clear(); SCENES.clear(); SLICES.clear(); }

    /**
     * Source and assembled models, least recently used first, within a heap budget: a modular kit has a model per module
     * combination, and a missed one only costs its rebuild. Two workers may build one once; either result is the same.
     */
    private static final class GeometryCache<K> {
        private static final long BYTES = 128L << 20;
        private final Map<K, List<ModelData>> entries = new java.util.LinkedHashMap<>(16, .75f, true);
        private long bytes;

        List<ModelData> get(K key, Supplier<List<ModelData>> build) {
            synchronized (this) {
                var found = entries.get(key);
                if (found != null) { return found; }
            }
            var built = build.get();
            synchronized (this) {
                if (entries.putIfAbsent(key, built) == null) { bytes += weight(built); }
                // The newest stays, however large: its placement is about to use it.
                for (var eldest = entries.entrySet().iterator(); bytes > BYTES && entries.size() > 1 && eldest.hasNext(); ) {
                    var entry = eldest.next();
                    if (entry.getValue() == built) { continue; }
                    bytes -= weight(entry.getValue());
                    eldest.remove();
                }
            }
            return built;
        }

        synchronized void clear() { entries.clear(); bytes = 0; }

        private static long weight(List<ModelData> levels) {
            long floats = 0;
            for (ModelData level : levels) {
                for (var mesh : level.meshes) { floats += mesh.vertices.length; }
            }
            return floats * Float.BYTES;
        }
    }

    /** Each fixture belongs to one Voronoi slice, including overhangs; clipped-away fixtures contribute no light. */
    static List<RigidGlb.NightLight> nightLights(Layout layout) {
        var source = LIGHTS.computeIfAbsent(layout.object().asset(), asset -> RigidGlb.nightLights(TilesetScenery.customBuildingFile(asset)));
        if (source.isEmpty()) { return List.of(); }
        var frame = frame(layout.anchor(), layout.object(), layout.base());
        float sizeScale = lightScale(frame);
        var board = BuildingVolumes.polygon(BuildingVolumes.boardOutline(layout.boardWidth(), layout.boardHeight()));
        var carried = BuildingVolumes.carried(layout.anchor(), layout.object(), layout.base());
        List<RigidGlb.NightLight> lights = new ArrayList<>();
        for (var light : source) {
            Vector3 position = new Vector3(light.position()).mul(frame);
            if (!board.contains(position.x, position.y)) { continue; }
            var helper = carrying(carried, position.x, position.y, position.z);
            Coords owner = helper == null ? nearest(layout.members(), position.x, position.y)
                  : helper.foot() == null ? nearest(layout.decks(), position.x, position.y)
                  : nearest(layout.decks(), helper.foot().x(), helper.foot().y());
            if (!layout.cell().equals(owner)) { continue; }
            position.sub(HexTile.centerX(owner, HexTile.MODEL_WIDTH), HexTile.centerY(owner, HexTile.HEIGHT), 0);
            lights.add(new RigidGlb.NightLight(position, light.color(), light.power(), light.size() * sizeScale));
        }
        return List.copyOf(lights);
    }

    /** The hex whose centre is nearest, null among none. The coordinates break a tie, so a point on a boundary has one owner. */
    private static Coords nearest(List<Coords> hexes, double x, double y) {
        return hexes.stream().min(Comparator.<Coords>comparingDouble(at -> {
            double dx = x - HexTile.centerX(at, HexTile.MODEL_WIDTH), dy = y - HexTile.centerY(at, HexTile.HEIGHT);
            return dx * dx + dy * dy;
        }).thenComparingInt(Coords::getX).thenComparingInt(Coords::getY)).orElse(null);
    }

    /** The first of the volumes round what goes with the surface that holds the point, null where it is the building's. */
    private static BuildingVolumes.Solid carrying(List<BuildingVolumes.Solid> carried, double x, double y, double z) {
        for (var helper : carried) { if (helper.contains(x, y, z)) { return helper; } }
        return null;
    }

    /** Maximum transformed basis length: rotating a nonuniform stretch must not change its finite reach. */
    static float lightScale(Matrix4 frame) {
        return (float) Math.sqrt(Math.max(new Vector3(1, 0, 0).rot(frame).len2(),
              Math.max(new Vector3(0, 1, 0).rot(frame).len2(), new Vector3(0, 0, 1).rot(frame).len2())));
    }

    private static synchronized Cached cached(BoardScene scene) {
        boolean dropped = SCENES.removeIf(cache -> cache.tiles().get() == null);
        for (var cache : SCENES) {
            if (cache.tiles().get() == scene.tiles() && cache.width() == scene.width() && cache.height() == scene.height()) { return cache; }
        }
        Map<String, List<BoardScene.Tile>> held = new java.util.HashMap<>();
        for (var tile : scene.tiles()) {
            var reference = tile.cover().reference();
            if (reference != null) { held.computeIfAbsent(reference.id(), ignored -> new ArrayList<>()).add(tile); }
        }
        Map<String, Members> members = new java.util.HashMap<>();
        held.forEach((id, tiles) -> members.put(id, new Members(
              tiles.stream().filter(tile -> tile.cover().surface() == 0 || roof(tile.cover()) > 0).map(BoardScene.Tile::coords).toList(),
              tiles.stream().filter(tile -> tile.cover().surface() != 0).map(BoardScene.Tile::coords).toList(),
              (int) tiles.stream().flatMap(tile -> tile.features().stream()).filter(GpuAuthoredBuilding::share).count())));
        var cache = new Cached(new WeakReference<>(scene.tiles()), scene.width(), scene.height(), Map.copyOf(members),
              new ConcurrentHashMap<>(), ConcurrentHashMap.newKeySet());
        if (SCENES.size() == SNAPSHOTS) {
            SCENES.removeFirst();
            dropped = true;
        }
        SCENES.add(cache);
        if (dropped) { SLICES.keySet().removeIf(layout -> SCENES.stream().noneMatch(kept -> kept.used().contains(layout))); }
        return cache;
    }

    static Map<Layout, Prepared> prepare(BoardScene scene, List<BoardScene.Tile> tiles) {
        Map<Layout, Prepared> result = new java.util.LinkedHashMap<>();
        Cached cache = cached(scene);
        for (var tile : tiles) {
            for (var feature : tile.features()) {
                if (!supports(feature)) { continue; }
                Layout layout = layout(scene, tile, feature);
                var key = new Placement(layout.anchor(), layout.object(), layout.base(), scene.width(), scene.height());
                // Named before it is cut, so dropping another snapshot leaves it.
                cache.used().add(layout);
                Prepared prepared = SLICES.get(layout);
                if (prepared == null) {
                    var members = members(scene, tile);
                    var whole = cache.placements().computeIfAbsent(key, ignored -> placement(layout, members == null ? 1 : members.shares(),
                          FILES.get(feature.asset(), () -> load(feature.asset()))));
                    prepared = SLICES.computeIfAbsent(layout, ignored -> slice(layout, whole));
                    // Every share cut: the whole placement's copy of its geometry has done its work in this snapshot.
                    int sliced = whole.sliced().incrementAndGet();
                    if (sliced >= whole.shares()) { cache.placements().remove(key); }
                }
                result.put(layout, prepared);
            }
        }
        return Map.copyOf(result);
    }

    private GpuAuthoredBuilding() { }

    static boolean supports(BoardScene.Feature feature) {
        return (feature.kind() == BoardScene.FeatureKind.BUILDING || feature.kind() == BoardScene.FeatureKind.PROP) && feature.decoration() != null
              && BuildingVolumes.of(feature.asset()).present();
    }

    /** Whether the feature is a hex's share of a building in the game: of the building, or of its surface. Else a prop. */
    static boolean share(BoardScene.Feature feature) { return feature.height() > 0 && supports(feature); }

    /** Whether the feature is the share of a building's surface over a hex. */
    static boolean deck(BoardScene.Feature feature) { return feature.kind() != BoardScene.FeatureKind.BUILDING && share(feature); }

    private static Members members(BoardScene scene, BoardScene.Tile tile) {
        var reference = tile.cover().reference();
        return reference == null ? null : cached(scene).members().get(reference.id());
    }

    /** Every hex of the building, its surface's and the fallen ones too. */
    static java.util.stream.Stream<Coords> hexes(BoardScene scene, BuildingVolumes.Reference reference) {
        var members = cached(scene).members().get(reference.id());
        return java.util.stream.Stream.concat(members.building().stream(), members.surface().stream());
    }

    /** The levels of the building that stands in the hex, or stood there; 0 where only its surface passes over it. */
    private static int roof(BoardScene.Cover cover) { return Math.max(cover.height(), cover.collapsedHeight()); }

    static Layout layout(BoardScene scene, BoardScene.Tile tile, BoardScene.Feature feature) {
        if (!share(feature)) {
            return new Layout(tile.coords(), tile.coords(), feature.decoration(), feature.elevation(), tile.elevation(),
                  0, BuildingInteriors.NO, List.of(tile.coords()), scene.width(), scene.height());
        }
        var cover = tile.cover();
        var members = members(scene, tile);
        if (deck(feature)) {
            // Without a hex of the building itself, its surface holds the whole model.
            return new Layout(tile.coords(), cover.reference().anchor(), feature.decoration(), feature.elevation(), tile.elevation(), 0,
                  BuildingInteriors.NO, members.building().isEmpty() ? members.surface() : List.of(), scene.width(), scene.height(),
                  members.surface(), cover.surface());
        }
        return new Layout(tile.coords(), cover.reference().anchor(), feature.decoration(), feature.elevation(), tile.elevation(),
              cover.height(), cover.interiors(), members.building(), scene.width(), scene.height());
    }

    static List<ModelData> load(String asset) {
        return RigidGlb.loadLods(TilesetScenery.customBuildingFile(asset),
              new File(Configuration.dataDir(), "models").toPath());
    }

    /** Palette cards assemble the same modules as the placed building, before any hex cuts. */
    static ModelData preview(String asset) {
        var source = load(asset).getFirst();
        return assemble(source, BuildingVolumes.of(asset), 3, 0, new Matrix4()).data(asset, source);
    }

    private static GeneratedMesh assemble(ModelData source, BuildingVolumes.Definition definition, int levels, long seed, Matrix4 frame) {
        var result = new GeneratedMesh();
        for (var module : definition.modules(levels, seed)) {
            Matrix4 placed = new Matrix4(frame).translate(0, 0, (float) module.lift());
            for (int i = 0; i < source.nodes.size(); i++) {
                var node = source.nodes.get(i);
                if (definition.modular()) { module(result, source, node, placed, module.role()); }
                else { result.placed(source, node, placed); }
            }
        }
        return result;
    }

    private static void module(GeneratedMesh target, ModelData source, ModelNode node, Matrix4 frame, String role) {
        if (BuildingVolumes.role(node.id).equals(role)) { target.placed(source, node, frame); return; }
        Matrix4 parent = new Matrix4(frame).mul(new Matrix4(node.translation == null ? Vector3.Zero : node.translation,
              node.rotation == null ? new Quaternion() : node.rotation, node.scale == null ? new Vector3(1, 1, 1) : node.scale));
        if (node.children != null) { for (var child : node.children) { module(target, source, child, parent, role); } }
    }

    /**
     * Whether the inside of a share shows from outside, as {@link ConnectedKit#open} tells of a kit building: a member
     * beside it, or beside a member it adjoins, has collapsed, which leaves the cut between them open.
     */
    static boolean open(BoardScene scene, Layout layout) {
        var tile = scene.tile(layout.cell());
        var reference = tile.cover().reference();
        if (reference == null) { return false; }
        for (int direction = -1; direction < 6; direction++) {
            var at = direction < 0 ? tile : scene.neighbor(tile, direction);
            if (at == null || !member(reference, at)) { continue; }
            for (int beside = 0; beside < 6; beside++) {
                var other = scene.neighbor(at, beside);
                if (other != null && missing(reference, other)) { return true; }
            }
        }
        return false;
    }

    private static boolean member(BuildingVolumes.Reference reference, BoardScene.Tile tile) {
        var other = tile.cover().reference();
        return other != null && reference.id().equals(other.id());
    }

    static boolean missing(BuildingVolumes.Reference reference, BoardScene.Tile tile) {
        return tile.cover().collapsed() && member(reference, tile);
    }

    static Prepared prepare(Layout layout, List<ModelData> source) {
        return slice(layout, placement(layout, 1, source));
    }

    /** Cut and seal the whole placement first. Internal member cuts remain open for floors and destruction. */
    private static Whole placement(Layout layout, int shares, List<ModelData> source) {
        var definition = BuildingVolumes.of(layout.object().asset());
        var object = layout.object();
        var frame = frame(layout.anchor(), object, layout.base());
        var assembly = new Assembly(object.asset(), definition.modules(object.levels(), BuildingVolumes.seed(object)));
        var assembled = ASSEMBLIES.get(assembly, () -> GpuBuilding.lods(source).stream()
              .<ModelData>map(lod -> assemble(lod, definition, object.levels(), BuildingVolumes.seed(object), new Matrix4())
                    .data(object.asset(), lod)).toList());
        var solids = BuildingVolumes.placed(layout.anchor(), object, layout.base());
        var carried = BuildingVolumes.carried(layout.anchor(), object, layout.base());
        List<Geometry> levels = new ArrayList<>();
        for (ModelData lod : assembled) {
            GeneratedMesh whole = new GeneratedMesh();
            for (int i = 0; i < lod.nodes.size(); i++) { whole.placed(lod, lod.nodes.get(i), frame); }
            var clipped = AuthoredBoardClip.clip(whole, lod, layout.boardWidth(), layout.boardHeight(), solids);
            var mesh = new GeneratedMesh();
            for (var node : clipped.nodes) { mesh.placed(clipped, node, new Matrix4()); }
            // Only its material metadata is needed after conversion; do not retain a second copy of every vertex.
            clipped.meshes.clear(); clipped.nodes.clear();
            levels.add(split(clipped, mesh, carried));
        }
        return new Whole(List.copyOf(levels), shares, solids, BuildingVolumes.surfaces(layout.anchor(), object, layout.base()),
              BuildingVolumes.roofs(solids), new ConcurrentHashMap<>(), new AtomicInteger());
    }

    /** The authored frame in model units, shared with the immediate editor transform preview. */
    static Matrix4 frame(Coords anchor, BoardDecoration object, double base) {
        float x = HexTile.centerX(anchor, HexTile.MODEL_WIDTH) + (float) object.x() * HexTile.MODEL_WIDTH;
        float y = HexTile.centerY(anchor, HexTile.HEIGHT) + (float) object.y() * HexTile.HEIGHT;
        return BoardFeatures.rotateDecoration(new Matrix4().setToTranslation(x, y, (float) base * HexTile.LEVEL_HEIGHT), object)
              .scale((float) (object.scale() * object.stretch().x() * (object.mirror() ? -1 : 1)),
                    (float) (object.scale() * object.stretch().y()), (float) (object.scale() * object.stretch().z()));
    }

    /** Every face whole to the building, or to the volume round its middle ({@link #carrying}). */
    private static Geometry split(ModelData source, GeneratedMesh mesh, List<BuildingVolumes.Solid> carried) {
        if (carried.isEmpty()) { return new Geometry(source, mesh, new GeneratedMesh(), Map.of()); }
        GeneratedMesh building = new GeneratedMesh(), deck = new GeneratedMesh();
        Map<BuildingVolumes.Solid, GeneratedMesh> masts = new java.util.LinkedHashMap<>();
        mesh.parts.forEach((material, part) -> {
            for (int i = 0; i < part.size; i += 3 * RigidGlb.STRIDE) {
                double x = 0, y = 0, z = 0;
                for (int k = i; k < i + 3 * RigidGlb.STRIDE; k += RigidGlb.STRIDE) {
                    x += part.items[k] / 3; y += part.items[k + 1] / 3; z += part.items[k + 2] / 3;
                }
                var helper = carrying(carried, x, y, z);
                var target = helper == null ? building : helper.foot() == null ? deck
                      : masts.computeIfAbsent(helper, ignored -> new GeneratedMesh());
                target.triangles(material, 1).addAll(part.items, i, 3 * RigidGlb.STRIDE);
            }
        });
        return new Geometry(source, building, deck, masts);
    }

    /**
     * The part of the mesh nearer to the hex's centre than to those of the other {@code hexes}. This Voronoi cell of the
     * hexes' centres equals their shared hex edges. At outside edges it also owns the visual fringe, so decorative
     * overhangs disappear with a member rather than becoming scraps.
     */
    private static GeneratedMesh share(GeneratedMesh mesh, Coords cell, List<Coords> hexes) {
        if (mesh.parts.isEmpty() || !hexes.contains(cell)) { return new GeneratedMesh(); }
        float cx = HexTile.centerX(cell, HexTile.MODEL_WIDTH), cy = HexTile.centerY(cell, HexTile.HEIGHT);
        List<GeneratedMesh.Keep> boundaries = new ArrayList<>();
        for (Coords other : hexes.stream().sorted(Comparator.comparingDouble(at -> {
            double x = HexTile.centerX(at, HexTile.MODEL_WIDTH) - cx, y = HexTile.centerY(at, HexTile.HEIGHT) - cy;
            return x * x + y * y;
        })).toList()) {
            if (other.equals(cell)) { continue; }
            double dx = HexTile.centerX(other, HexTile.MODEL_WIDTH) - cx, dy = HexTile.centerY(other, HexTile.HEIGHT) - cy;
            double length = Math.hypot(dx, dy);
            boundaries.add((px, py) -> length * .5 - (px - cx) * (dx / length) - (py - cy) * (dy / length));
        }
        // Bound the otherwise unbounded Voronoi region by this mesh's visual envelope, once per share.
        float minX = Float.MAX_VALUE, minY = Float.MAX_VALUE, maxX = -Float.MAX_VALUE, maxY = -Float.MAX_VALUE;
        for (var part : mesh.parts.values()) {
            for (int i = 0; i < part.size; i += RigidGlb.STRIDE) {
                minX = Math.min(minX, part.items[i]); maxX = Math.max(maxX, part.items[i]);
                minY = Math.min(minY, part.items[i + 1]); maxY = Math.max(maxY, part.items[i + 1]);
            }
        }
        List<float[]> polygon = List.of(new float[] {minX - 1, minY - 1}, new float[] {maxX + 1, minY - 1},
              new float[] {maxX + 1, maxY + 1}, new float[] {minX - 1, maxY + 1});
        for (var boundary : boundaries) { polygon = GeneratedMesh.clip(polygon, boundary); }
        if (polygon.isEmpty()) { return new GeneratedMesh(); }
        minX = Float.MAX_VALUE; minY = Float.MAX_VALUE; maxX = -Float.MAX_VALUE; maxY = -Float.MAX_VALUE;
        for (var corner : polygon) {
            minX = Math.min(minX, corner[0]); maxX = Math.max(maxX, corner[0]);
            minY = Math.min(minY, corner[1]); maxY = Math.max(maxY, corner[1]);
        }
        // Only planes touching the final convex region can cut it; distant members are redundant.
        List<float[]> region = polygon;
        var active = boundaries.stream().filter(plane -> region.stream().anyMatch(p -> Math.abs(plane.at(p[0], p[1])) < .02)).toList();
        return mesh.clipped(active, minX - .01f, minY - .01f, maxX + .01f, maxY + .01f);
    }

    private static Prepared slice(Layout layout, Whole placed) {
        var object = layout.object();
        Matrix4 unplace = frame(layout.anchor(), object, layout.base()).inv();
        BoundingBox localBounds = new BoundingBox().inf();
        Vector3 localPoint = new Vector3();
        float cx = HexTile.centerX(layout.cell(), HexTile.MODEL_WIDTH), cy = HexTile.centerY(layout.cell(), HexTile.HEIGHT);
        List<ModelData> levels = new ArrayList<>();
        // The near share's triangles: the walls its floors keep clear of.
        List<Vector3> shell = new ArrayList<>();
        for (Geometry lod : placed.levels()) {
            var share = share(lod.mesh(), layout.cell(), layout.members());
            share.add(share(lod.deck(), layout.cell(), layout.decks()));
            lod.masts().forEach((mast, mesh) -> {
                if (layout.cell().equals(nearest(layout.decks(), mast.foot().x(), mast.foot().y()))) { share.add(mesh); }
            });
            for (var part : share.parts.values()) {
                for (int i = 0; i < part.size; i += RigidGlb.STRIDE) {
                    // Retain the near mesh's object-space envelope before the per-hex translation. Editor outlines
                    // then follow a preview transform without reading every mesh vertex again on the render thread.
                    if (levels.isEmpty()) { localBounds.ext(localPoint.set(part.items[i], part.items[i + 1], part.items[i + 2]).mul(unplace)); }
                    part.items[i] -= cx; part.items[i + 1] -= cy;
                    if (levels.isEmpty()) { shell.add(new Vector3(part.items[i], part.items[i + 1], part.items[i + 2])); }
                }
            }
            levels.add(share.data("authored-" + object.id() + "-" + layout.cell(), lod.source()));
        }
        List<Vector3> deck = new ArrayList<>();
        var sheet = layout.surface() == 0 ? null : BuildingVolumes.sheet(placed.surfaces(), layout.cell());
        if (sheet != null) {
            for (var t : sheet.triangles()) {
                for (var p : List.of(t.a(), t.b(), t.c())) {
                    deck.add(new Vector3((float) (p.x() - cx), (float) (p.y() - cy), (float) p.z()));
                }
            }
        }
        if (layout.height() == 0) {
            return new Prepared(layout, List.copyOf(levels), List.of(), List.of(), List.of(), localBounds, List.copyOf(deck));
        }
        Area cell = BuildingVolumes.hex(layout.cell());
        Area interiorCell = new Area(cell);
        // Floor slab edges must sit behind the neutral map cap, not flicker through its coincident plane.
        for (int edge = 0; edge < 6; edge++) {
            Coords neighbour = layout.cell().translated(HexTile.edgeDirection(edge));
            if (neighbour.getX() >= 0 && neighbour.getY() >= 0 && neighbour.getX() < layout.boardWidth() && neighbour.getY() < layout.boardHeight()) { continue; }
            int next = (edge + 1) % 6;
            var boundary = new Line2D.Double(HexTile.cornerX(layout.cell(), edge, HexTile.MODEL_WIDTH), HexTile.cornerY(layout.cell(), edge, HexTile.HEIGHT),
                  HexTile.cornerX(layout.cell(), next, HexTile.MODEL_WIDTH), HexTile.cornerY(layout.cell(), next, HexTile.HEIGHT));
            interiorCell.subtract(new Area(new BasicStroke(.08f, BasicStroke.CAP_SQUARE, BasicStroke.JOIN_MITER).createStrokedShape(boundary)));
        }
        List<List<Vector3>> floors = new ArrayList<>(), bodies = new ArrayList<>();
        if (layout.interiors() != BuildingInteriors.NO && !BuildingVolumes.tilted(object)) {
            for (int level = 0; level < layout.height(); level++) {
                float z = (layout.ground() + level) * HexTile.LEVEL_HEIGHT;
                if (level == 0 || layout.interiors() == BuildingInteriors.YES) {
                    Area floor = new Area(placed.sections().computeIfAbsent(z + .02, height -> BuildingVolumes.section(placed.solids(), height))); floor.intersect(interiorCell);
                    floor.transform(AffineTransform.getTranslateInstance(-cx, -cy));
                    Area body = floor;
                    // The ground floor's slab lies under the terrain. Above, the floor covers its storey's whole
                    // volume, overhangs included, but its slab has depth only where a volume (the storey below, a
                    // deck) reaches under it too; both edges keep clear of the walls beside the slab.
                    if (level > 0) {
                        var faces = GpuBuildingInterior.faces(shell, floorHeight(layout, level));
                        floor = GpuBuildingInterior.keepClear(floor, faces);
                        body = new Area(placed.sections().computeIfAbsent(z - GpuBuildingInterior.SLAB + .05,
                              height -> BuildingVolumes.section(placed.solids(), height)));
                        body.transform(AffineTransform.getTranslateInstance(-cx, -cy));
                        body.intersect(floor);
                        body = GpuBuildingInterior.keepClear(body, faces);
                    }
                    floors.add(GpuBuildingInterior.triangles(floor));
                    bodies.add(body == floor ? floors.getLast() : GpuBuildingInterior.triangles(body));
                }
            }
        }
        Area roof = new Area();
        boolean tilted = BuildingVolumes.tilted(object);
        placed.roofs().forEach((z, area) -> {
            // A slope still has one gameplay roof per hex. Support the whole covered footprint at that height,
            // rather than a narrow strip where the sloping mesh happens to cross the selected level band.
            if (tilted ? z > layout.ground() * HexTile.LEVEL_HEIGHT + .00001
                  : Math.ceil(z / HexTile.LEVEL_HEIGHT - 1e-5) == layout.ground() + layout.height()) { roof.add(area); }
        });
        roof.intersect(cell);
        roof.transform(AffineTransform.getTranslateInstance(-cx, -cy));
        List<Vector3> standing = new ArrayList<>();
        float roofZ = (layout.ground() + layout.height()) * HexTile.LEVEL_HEIGHT;
        for (var triangle : BoardTacticalGeometry.flat(roof, 0)) {
            standing.add(new Vector3(triangle.a()).set(triangle.a().x, triangle.a().y, roofZ));
            standing.add(new Vector3(triangle.b()).set(triangle.b().x, triangle.b().y, roofZ));
            standing.add(new Vector3(triangle.c()).set(triangle.c().x, triangle.c().y, roofZ));
        }
        return new Prepared(layout, List.copyOf(levels), List.copyOf(floors), List.copyOf(bodies),
              List.copyOf(standing), localBounds, List.copyOf(deck));
    }

    static float floorHeight(Layout layout, int level) {
        return (layout.ground() + level) * HexTile.LEVEL_HEIGHT + (level == 0 ? .04f : 0);
    }
}
