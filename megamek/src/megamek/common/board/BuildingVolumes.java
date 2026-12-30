/* Copyright (C) 2026 The MegaMek Team. SPDX-License-Identifier: GPL-3.0-or-later */
package megamek.common.board;

import java.awt.geom.Area;
import java.awt.geom.Path2D;
import java.awt.geom.PathIterator;
import java.awt.geom.Rectangle2D;
import java.io.File;
import java.io.Serializable;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.ToDoubleFunction;
import java.util.regex.Pattern;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import de.javagl.jgltf.model.AccessorByteData;
import de.javagl.jgltf.model.AccessorFloatData;
import de.javagl.jgltf.model.AccessorIntData;
import de.javagl.jgltf.model.AccessorShortData;
import de.javagl.jgltf.model.NodeModel;
import de.javagl.jgltf.model.io.GltfAssetReader;
import de.javagl.jgltf.model.io.v2.GltfAssetV2;
import de.javagl.jgltf.model.v2.GltfModelCreatorV2;
import jakarta.annotation.Nullable;
import megamek.common.Hex;
import megamek.logging.MMLogger;

/**
 * Authored, invisible GLB helpers: closed volumes, open walkable surfaces and the volumes that tell what of the model
 * belongs to such a surface. Shared by placement, gameplay-height baking and interior geometry; no GPU access.
 */
public final class BuildingVolumes {
    public static final double LEVEL = 18;
    private static final Pattern ROLE = Pattern.compile("(?:.*-)?(base|floor|level|top|roof)([0-9]+)$");
    private static final MMLogger LOGGER = MMLogger.create(BuildingVolumes.class);
    private static final Map<File, Definition> CACHE = new ConcurrentHashMap<>();
    private static final Definition NONE = new Definition(Map.of(), List.of(), List.of(), List.of());
    private static final String VOLUME = "building_volume", SURFACE = "building_surface", DECK = "building_deck", MAST = "building_mast";

    private BuildingVolumes() { }

    /** Survives collapse: the placement belongs to its anchor even after that hex loses its building terrain. */
    public record Reference(String id, Coords anchor) implements Serializable { }

    /**
     * The ids of the building models the board's hexes ({@code hexes}: each by its place) belong to: saved membership,
     * including collapsed hexes, never inferred from current artwork.
     */
    public static Set<String> referenceIds(Board board, Function<Coords, Hex> hexes) {
        Set<String> result = new HashSet<>();
        for (int x = 0; x < board.getWidth(); x++) {
            for (int y = 0; y < board.getHeight(); y++) {
                Hex hex = hexes.apply(new Coords(x, y));
                if (hex != null && hex.getBuildingReference() != null) { result.add(hex.getBuildingReference().id()); }
            }
        }
        return result;
    }

    /** Four corners that tell any two poses of a model apart. */
    private static final List<Solid> FRAME = List.of(new Solid("", List.of(
          new Triangle(new Point(0, 0, 0), new Point(500, 0, 0), new Point(0, 500, 0)),
          new Triangle(new Point(0, 0, 0), new Point(500, 0, 0), new Point(0, 0, 500)))));

    /**
     * Map sheets can each hold a part of one building, every sheet with its own placement of the same model at the same
     * place. On the assembled board they become one placement, the first of them.
     */
    public static void joinParts(Board board) {
        record Placement(BoardDecoration object, Reference reference, List<Point> corners) { }
        List<Placement> placements = new ArrayList<>();
        Map<String, Reference> joined = new HashMap<>();
        for (int x = 0; x < board.getWidth(); x++) {
            for (int y = 0; y < board.getHeight(); y++) {
                Coords at = new Coords(x, y);
                Hex hex = board.getHex(at);
                if (hex == null) { continue; }
                List<BoardDecoration> kept = new ArrayList<>(hex.getDecorations());
                kept.removeIf(object -> {
                    if (object.asset() == null || !object.asset().startsWith("buildings/")) { return false; }
                    var placement = new Placement(object, new Reference(object.id(), at),
                          placed(FRAME, at, object, object.placement().level(hex)).getFirst().triangles().stream()
                                .flatMap(t -> Stream.of(t.a(), t.b(), t.c())).toList());
                    var first = placements.stream().filter(other -> other.object().asset().equals(object.asset())
                          && other.object().levels() == object.levels() && samePlace(other.corners(), placement.corners())).findFirst();
                    first.ifPresentOrElse(part -> joined.put(object.id(), part.reference()), () -> placements.add(placement));
                    return first.isPresent();
                });
                if (kept.size() < hex.getDecorations().size()) { hex.setDecorations(kept); }
            }
        }
        if (joined.isEmpty()) { return; }
        for (int x = 0; x < board.getWidth(); x++) {
            for (int y = 0; y < board.getHeight(); y++) {
                Hex hex = board.getHex(x, y);
                var reference = hex == null ? null : hex.getBuildingReference();
                if (reference != null) { hex.setBuildingReference(joined.getOrDefault(reference.id(), reference)); }
            }
        }
    }

    /** Whether two placements of a model lie on each other, up to the rounding of their anchors and offsets. */
    private static boolean samePlace(List<Point> corners, List<Point> others) {
        return IntStream.range(0, corners.size()).allMatch(i -> {
            Point a = corners.get(i), b = others.get(i);
            return Math.abs(a.x() - b.x()) < .05 && Math.abs(a.y() - b.y()) < .05 && Math.abs(a.z() - b.z()) < .05;
        });
    }

    public record Point(double x, double y, double z) { }
    public record Triangle(Point a, Point b, Point c) { }

    /**
     * A helper mesh, closed but for a walkable surface. {@code foot}: where the mast in it stands on the surface, null for
     * every other helper ({@link Definition#carried}).
     */
    public record Solid(String role, List<Triangle> triangles, @Nullable Point foot) {
        public Solid(String role, List<Triangle> triangles) { this(role, triangles, null); }

        /** Whether the point lies in this helper, a closed convex volume. */
        public boolean contains(double x, double y, double z) {
            for (Triangle t : triangles) {
                Point a = t.a(), b = t.b(), c = t.c();
                double ux = b.x() - a.x(), uy = b.y() - a.y(), uz = b.z() - a.z(), vx = c.x() - a.x(), vy = c.y() - a.y(), vz = c.z() - a.z();
                if ((uy * vz - uz * vy) * (x - a.x()) + (uz * vx - ux * vz) * (y - a.y()) + (ux * vy - uy * vx) * (z - a.z()) > 0) { return false; }
            }
            return true;
        }
    }

    public record Module(String role, double lift) { }

    /**
     * Visible module ground heights and the helper meshes in the same authored coordinate frame: the closed volumes
     * ({@code solids}) and the open sheets a unit can stand on with only air beneath ({@code surfaces}). {@code carried}:
     * closed convex volumes round what of the model goes with the surfaces, not with the building under them: first the
     * masts, each of which stands whole in the hex of its foot, then the surfaces' own bodies, which their hexes share.
     */
    public record Definition(Map<String, Double> grounds, List<Solid> solids, List<Solid> surfaces, List<Solid> carried) {
        public boolean present() { return !solids.isEmpty() || !surfaces.isEmpty(); }
        public boolean modular() {
            return List.of("base", "floor", "roof").stream().allMatch(prefix -> grounds.keySet().stream().anyMatch(k -> k.startsWith(prefix)));
        }

        public List<Module> modules(int levels, long seed) {
            if (!modular()) { return List.of(new Module("", 0)); }
            List<String> chosen = select(grounds.keySet(), Math.max(1, levels), seed);
            List<Module> result = new ArrayList<>();
            for (int i = 0; i < chosen.size(); i++) {
                String role = chosen.get(i);
                result.add(new Module(role, i * LEVEL - grounds.get(role)));
            }
            return List.copyOf(result);
        }

        public List<Solid> assemble(int levels, long seed) { return assemble(solids, levels, seed); }

        private List<Solid> assemble(List<Solid> helpers, int levels, long seed) {
            List<Solid> result = new ArrayList<>();
            for (Module module : modules(levels, seed)) {
                for (Solid solid : helpers) {
                    if (!solid.role().equals(module.role())) { continue; }
                    result.add(transform(solid, p -> new Point(p.x(), p.y(), p.z() + module.lift())));
                }
            }
            return List.copyOf(result);
        }
    }

    /**
     * The same deterministic module choice used by ordinary connected kits and authored multi-hex buildings: a base,
     * a floor for each storey above it, a roof. Where the kit has {@code top} modules, the storey under the roof is one
     * of those instead of a floor: its windows' heads, an attic, whatever ends a wall under its eave. A building of one
     * level is its base alone, or one of the kit's {@code single} modules where it has them: a storey at once on the
     * ground and under the roof, as a vehicle's hull runs from its belly to its glacis.
     */
    public static List<String> select(Set<String> roles, int levels, long seed) {
        var random = new SplittableRandom(seed);
        Function<String, String> pick = prefix -> {
            var options = roles.stream().filter(role -> role.startsWith(prefix)).sorted().toList();
            return options.get(random.nextInt(options.size()));
        };
        String roof = pick.apply("roof");
        List<String> result = new ArrayList<>();
        boolean single = levels == 1 && roles.stream().anyMatch(role -> role.startsWith("single"));
        result.add(pick.apply(single ? "single" : "base"));
        boolean topped = roles.stream().anyMatch(role -> role.startsWith("top"));
        for (int i = 1; i < levels; i++) { result.add(pick.apply(topped && i == levels - 1 ? "top" : "floor")); }
        result.add(roof);
        return List.copyOf(result);
    }

    public static long seed(BoardDecoration object) { return object.id().hashCode(); }

    /** Full turns keep the building upright; any other X/Y rotation disables its interior floors. */
    public static boolean tilted(BoardDecoration object) {
        return Math.abs(Math.IEEEremainder(object.rotationX(), 360)) > 1e-7
              || Math.abs(Math.IEEEremainder(object.rotationY(), 360)) > 1e-7;
    }

    /** Cosmetic metadata never changes coverage or revives collapsed building hexes. */
    public static boolean sameGeometry(BoardDecoration a, BoardDecoration b) {
        return a.asset().equals(b.asset()) && a.x() == b.x() && a.y() == b.y() && a.rotation() == b.rotation()
              && a.rotationX() == b.rotationX() && a.rotationY() == b.rotationY() && a.mirror() == b.mirror()
              && a.scale() == b.scale() && a.stretch().equals(b.stretch()) && a.placement().equals(b.placement())
              && a.levels() == b.levels();
    }

    public static String role(String name) {
        var match = ROLE.matcher(name == null ? "" : name);
        return match.matches() ? (match.group(1).equals("level") ? "floor" : match.group(1)) + match.group(2) : "";
    }

    /** Whether a node is one of the helpers or their group {@code building_volumes}: never drawn. */
    public static boolean helper(String name) {
        return name != null && Stream.of(VOLUME, SURFACE, DECK, MAST).anyMatch(name::startsWith);
    }

    public static Definition of(String asset) {
        if (asset == null || !asset.startsWith("buildings/")) { return NONE; }
        File file = TilesetScenery.customBuildingFile(asset).getAbsoluteFile();
        if (!file.getName().endsWith(".glb")) { return NONE; }
        return CACHE.computeIfAbsent(file, BuildingVolumes::read);
    }

    public static void reload() { CACHE.clear(); }

    private static Definition read(File file) {
        if (!file.isFile()) { return NONE; }
        try (var input = Files.newInputStream(file.toPath())) {
            if (!(new GltfAssetReader().readWithoutReferences(input) instanceof GltfAssetV2 binary)) { return NONE; }
            // These are authored meshes, not material textures. Headless conversion never opens image references.
            binary.getImageReferences().forEach(image -> image.getTarget().accept(ByteBuffer.allocate(0)));
            var model = GltfModelCreatorV2.create(binary);
            List<Solid> solids = new ArrayList<>(), surfaces = new ArrayList<>(), decks = new ArrayList<>(), carried = new ArrayList<>();
            Map<String, Double> grounds = new LinkedHashMap<>();
            Integer scene = binary.getGltf().getScene();
            for (NodeModel root : model.getSceneModels().get(scene == null ? 0 : scene).getNodeModels()) {
                read(root, "", null, grounds, Map.of(VOLUME, solids, SURFACE, surfaces, DECK, decks, MAST, carried));
            }
            carried.addAll(decks);
            return new Definition(Map.copyOf(grounds), List.copyOf(solids), List.copyOf(surfaces), List.copyOf(carried));
        } catch (Exception failure) {
            LOGGER.warn("Cannot read building volumes in {}: {}", file, failure.getMessage());
            return NONE;
        }
    }

    /** {@code group}: the kind of the node's helper group, null outside one; {@code helpers}: the list of each kind. */
    private static void read(NodeModel node, String parentRole, String group, Map<String, Double> grounds, Map<String, List<Solid>> helpers) {
        String name = node.getName() == null ? "" : node.getName();
        if (name.matches(".*-lod[1-9][0-9]*")) { return; }
        String ownRole = role(name), role = ownRole.isEmpty() ? parentRole : ownRole;
        String kind = helpers.keySet().stream().filter(name::startsWith).findFirst().orElse(group);
        List<Triangle> triangles = triangles(node);
        if (kind != null && !triangles.isEmpty()) {
            float[] m = node.computeGlobalTransform(null);
            // The node's own origin is where its mast stands.
            helpers.get(kind).add(new Solid(role, List.copyOf(triangles), kind.equals(MAST) ? new Point(m[12], -m[14], m[13]) : null));
        }
        else if (!role.isEmpty() && !triangles.isEmpty()) {
            double bottom = triangles.stream().flatMap(t -> List.of(t.a(), t.b(), t.c()).stream()).mapToDouble(Point::z).min().orElse(0);
            grounds.merge(role, bottom, Math::min);
        }
        for (NodeModel child : node.getChildren()) { read(child, role, kind, grounds, helpers); }
    }

    private static List<Triangle> triangles(NodeModel node) {
        List<Triangle> result = new ArrayList<>();
        float[] m = node.computeGlobalTransform(null);
        for (var mesh : node.getMeshModels()) {
            for (var primitive : mesh.getMeshPrimitiveModels()) {
                var positions = (AccessorFloatData) primitive.getAttributes().get("POSITION").getAccessorData();
                var indices = primitive.getIndices() == null ? null : primitive.getIndices().getAccessorData();
                int count = indices == null ? positions.getNumElements() : indices.getNumElements();
                for (int i = 0; i + 2 < count; i += 3) {
                    List<Point> points = new ArrayList<>(3);
                    for (int k = 0; k < 3; k++) {
                        int index = switch (indices) {
                            case null -> i + k;
                            case AccessorByteData values -> values.getInt(i + k, 0);
                            case AccessorShortData values -> values.getInt(i + k, 0);
                            case AccessorIntData values -> (int) values.getLong(i + k, 0);
                            default -> throw new IllegalArgumentException("Unsupported volume indices");
                        };
                        float x = positions.get(index, 0), y = positions.get(index, 1), z = positions.get(index, 2);
                        points.add(new Point(m[0] * x + m[4] * y + m[8] * z + m[12],
                              -(m[2] * x + m[6] * y + m[10] * z + m[14]), m[1] * x + m[5] * y + m[9] * z + m[13]));
                    }
                    result.add(new Triangle(points.get(0), points.get(1), points.get(2)));
                }
            }
        }
        return result;
    }

    private static Solid transform(Solid solid, Function<Point, Point> frame) {
        return new Solid(solid.role(), solid.triangles().stream().map(t -> new Triangle(frame.apply(t.a()), frame.apply(t.b()), frame.apply(t.c()))).toList(),
              solid.foot() == null ? null : frame.apply(solid.foot()));
    }

    public static List<Solid> placed(Coords anchor, BoardDecoration object, double base) {
        return placed(Definition::solids, anchor, object, base);
    }

    /** The placement's walkable surfaces, in the frame of its volumes ({@link #placed}). */
    public static List<Solid> surfaces(Coords anchor, BoardDecoration object, double base) {
        return placed(Definition::surfaces, anchor, object, base);
    }

    /** The volumes round what goes with the placement's surfaces ({@link Definition#carried}), in the same frame. */
    public static List<Solid> carried(Coords anchor, BoardDecoration object, double base) {
        return placed(Definition::carried, anchor, object, base);
    }

    private static List<Solid> placed(Function<Definition, List<Solid>> helpers, Coords anchor, BoardDecoration object, double base) {
        var definition = of(object.asset());
        return placed(definition.assemble(helpers.apply(definition), object.levels(), seed(object)), anchor, object, base);
    }

    private static List<Solid> placed(List<Solid> helpers, Coords anchor, BoardDecoration object, double base) {
        double x = HexTile.centerX(anchor, HexTile.MODEL_WIDTH) + object.x() * HexTile.MODEL_WIDTH;
        double y = HexTile.centerY(anchor, HexTile.HEIGHT) + object.y() * HexTile.HEIGHT;
        return helpers.stream().map(solid -> transform(solid, p -> {
            double[] v = object.rotateVector(p.x() * object.scale() * object.stretch().x() * (object.mirror() ? -1 : 1),
                  p.y() * object.scale() * object.stretch().y(), p.z() * object.scale() * object.stretch().z());
            return new Point(x + v[0], y + v[1], base * LEVEL + v[2]);
        })).map(solid -> object.mirror() ? new Solid(solid.role(), solid.triangles().stream()
              .map(t -> new Triangle(t.a(), t.c(), t.b())).toList(), solid.foot()) : solid).toList();
    }

    /**
     * Exposed upward faces of structural volumes, excluding decorative geometry. Slopes are projected in level-high
     * bands so a tilted volume supplies horizontal gameplay roofs at different heights. Higher bands cover lower ones.
     */
    public static Map<Double, Area> roofs(List<Solid> solids) {
        Map<Double, Path2D.Double> paths = new java.util.TreeMap<>(Comparator.reverseOrder());
        for (Solid solid : solids) {
            for (Triangle t : solid.triangles()) {
                if (projected(t) <= .000005) { continue; }
                double min = Math.min(t.a().z(), Math.min(t.b().z(), t.c().z()));
                double max = Math.max(t.a().z(), Math.max(t.b().z(), t.c().z()));
                if (max - min <= .001) {
                    triangle(paths.computeIfAbsent(Math.rint(max * 1000) / 1000, ignored -> new Path2D.Double()), t);
                    continue;
                }
                for (double top = (Math.floor(min / LEVEL) + 1) * LEVEL; top < max + LEVEL - .00001; top += LEVEL) {
                    var band = clipHeight(clipHeight(List.of(t.a(), t.b(), t.c()), top - LEVEL, true), top, false);
                    if (band.size() < 3) { continue; }
                    Path2D.Double path = paths.computeIfAbsent(top, ignored -> new Path2D.Double());
                    for (int i = 1; i + 1 < band.size(); i++) { triangle(path, new Triangle(band.getFirst(), band.get(i), band.get(i + 1))); }
                }
            }
        }
        Map<Double, Area> caps = new java.util.TreeMap<>(Comparator.reverseOrder());
        paths.forEach((z, path) -> caps.put(z, new Area(path)));
        Area covered = new Area();
        for (Area cap : caps.values()) {
            Area original = new Area(cap);
            cap.subtract(covered);
            covered.add(original);
        }
        return caps;
    }

    /** Clip one convex face at a horizontal plane, retaining its original winding. */
    private static List<Point> clipHeight(List<Point> points, double z, boolean above) {
        return clip(points, p -> above ? p.z() - z : z - p.z());
    }

    /** The part of a convex face where {@code inside}, linear over space, is not negative; it keeps its winding. */
    private static List<Point> clip(List<Point> points, ToDoubleFunction<Point> inside) {
        List<Point> result = new ArrayList<>();
        if (points.isEmpty()) { return result; }
        Point a = points.getLast();
        for (Point b : points) {
            double from = inside.applyAsDouble(a), to = inside.applyAsDouble(b);
            if (from >= 0 != to >= 0) {
                double t = from / (from - to);
                result.add(new Point(a.x() + t * (b.x() - a.x()), a.y() + t * (b.y() - a.y()), a.z() + t * (b.z() - a.z())));
            }
            if (to >= 0) { result.add(b); }
            a = b;
        }
        return result;
    }

    /** One walkable surface over one hex: its upward faces cut at the hex's sides, their projected area and mean height (model units). */
    public record Sheet(List<Triangle> triangles, double area, double height) { }

    /** The walkable surface that covers at least half of the hex, the higher of two; null when none does. */
    public static @Nullable Sheet sheet(List<Solid> surfaces, Coords at) {
        double half = area(hex(at)) * (.5 - 1e-6);
        return surfaces.stream().map(surface -> cut(surface, at)).filter(sheet -> sheet.area() >= half)
              .max(Comparator.comparingDouble(Sheet::height)).orElse(null);
    }

    private static Sheet cut(Solid surface, Coords at) {
        var bounds = hex(at).getBounds2D();
        List<Triangle> triangles = new ArrayList<>();
        double area = 0, volume = 0;
        for (Triangle t : surface.triangles()) {
            if (projected(t) <= 1e-9 || Math.max(t.a().x(), Math.max(t.b().x(), t.c().x())) <= bounds.getMinX()
                  || Math.min(t.a().x(), Math.min(t.b().x(), t.c().x())) >= bounds.getMaxX()
                  || Math.max(t.a().y(), Math.max(t.b().y(), t.c().y())) <= bounds.getMinY()
                  || Math.min(t.a().y(), Math.min(t.b().y(), t.c().y())) >= bounds.getMaxY()) { continue; }
            List<Point> face = List.of(t.a(), t.b(), t.c());
            for (int side = 0; side < 6; side++) {
                double x = HexTile.cornerX(at, side, HexTile.MODEL_WIDTH), y = HexTile.cornerY(at, side, HexTile.HEIGHT);
                double dx = HexTile.cornerX(at, (side + 1) % 6, HexTile.MODEL_WIDTH) - x, dy = HexTile.cornerY(at, (side + 1) % 6, HexTile.HEIGHT) - y;
                face = clip(face, p -> dx * (p.y() - y) - dy * (p.x() - x));
            }
            for (int i = 1; i + 1 < face.size(); i++) {
                Triangle piece = new Triangle(face.getFirst(), face.get(i), face.get(i + 1));
                double size = projected(piece);
                if (size <= 1e-9) { continue; }
                triangles.add(piece);
                area += size;
                volume += size * (piece.a().z() + piece.b().z() + piece.c().z()) / 3;
            }
        }
        return new Sheet(List.copyOf(triangles), area, area == 0 ? 0 : volume / area);
    }

    /** The area of a face seen from above; negative when it faces down. */
    private static double projected(Triangle t) {
        return ((t.b().x() - t.a().x()) * (t.c().y() - t.a().y()) - (t.b().y() - t.a().y()) * (t.c().x() - t.a().x())) / 2;
    }

    /**
     * The hexes a placement's walkable surfaces cover, and the height of each one's deck over its ground: the surface's
     * mean height over the hex, to the nearest level. {@code covers}: the placement's buildings ({@link #covers}); a
     * surface no higher than the roof in its hex gives no deck. {@code board} has null where no hex can be a member.
     */
    public static Map<Coords, Integer> decks(Coords anchor, BoardDecoration object, Map<Coords, Cover> covers, Function<Coords, Hex> board) {
        Map<Coords, Integer> result = new LinkedHashMap<>();
        var surfaces = surfaces(anchor, object, object.placement().level(board.apply(anchor)));
        if (surfaces.isEmpty()) { return result; }
        Path2D.Double path = new Path2D.Double();
        surfaces.forEach(surface -> surface.triangles().forEach(t -> triangle(path, t)));
        for (Coords at : cells(path.getBounds2D(), board)) {
            Sheet sheet = sheet(surfaces, at);
            if (sheet == null) { continue; }
            int deck = (int) Math.floor(sheet.height() / LEVEL - board.apply(at).getLevel() + .5 + 1e-6);
            if (deck > (covers.containsKey(at) ? covers.get(at).height() : 0)) { result.put(at, deck); }
        }
        return result;
    }

    /** The board's hexes that can touch {@code bounds}. */
    private static List<Coords> cells(Rectangle2D bounds, Function<Coords, Hex> board) {
        List<Coords> result = new ArrayList<>();
        int minX = (int) Math.floor(bounds.getMinX() / (HexTile.MODEL_WIDTH * .75)) - 1;
        int maxX = (int) Math.ceil(bounds.getMaxX() / (HexTile.MODEL_WIDTH * .75)) + 1;
        int minY = (int) Math.floor(-bounds.getMaxY() / HexTile.HEIGHT) - 2;
        int maxY = (int) Math.ceil(-bounds.getMinY() / HexTile.HEIGHT) + 1;
        for (int x = minX; x <= maxX; x++) {
            for (int y = minY; y <= maxY; y++) {
                Coords at = new Coords(x, y);
                if (board.apply(at) != null) { result.add(at); }
            }
        }
        return result;
    }

    /** A covered hex's baked gameplay height, and the area of the placement's exposed roofs over it (model units). */
    public record Cover(int height, double area) { }

    /** Covered hexes and baked gameplay heights ({@link #covers}). */
    public static Map<Coords, Integer> coverage(Coords anchor, BoardDecoration object, int width, int height, Function<Coords, Hex> board) {
        Map<Coords, Integer> result = new LinkedHashMap<>();
        covers(anchor, object, width, height, board).forEach((at, cover) -> result.put(at, cover.height()));
        return result;
    }

    public static Map<Coords, Cover> covers(Coords anchor, BoardDecoration object, int width, int height, Function<Coords, Hex> board) {
        return covers(anchor, object, at -> at.getX() >= 0 && at.getX() < width && at.getY() >= 0 && at.getY() < height ? board.apply(at) : null);
    }

    /**
     * Covered hexes, what each holds and how much of it. Largest roof area wins; equal areas choose the taller roof.
     * {@code board} has null where no hex can be covered.
     */
    public static Map<Coords, Cover> covers(Coords anchor, BoardDecoration object, Function<Coords, Hex> board) {
        double base = object.placement().level(board.apply(anchor));
        Map<Double, Area> roofs = roofs(placed(anchor, object, base));
        Area footprint = new Area();
        roofs.values().forEach(footprint::add);
        Map<Coords, Cover> result = new LinkedHashMap<>();
        Map<Integer, Area> exposed = new LinkedHashMap<>();
        for (Coords at : cells(footprint.getBounds2D(), board)) {
            // Tilting around the base can bury part of a volume. Buried surfaces contribute no building height.
            int ground = board.apply(at).getLevel();
            Area cell = hex(at);
            Area covered = new Area(exposed.computeIfAbsent(ground, ignored -> {
                Area above = new Area();
                roofs.forEach((z, area) -> { if (z > ground * LEVEL + .00001) { above.add(area); } });
                return above;
            }));
            covered.intersect(cell);
            double cellArea = area(cell), coveredArea = area(covered);
            if (coveredArea + cellArea * 1e-6 < cellArea * .5) { continue; }
            double roof = dominant(roofs, cell, ground * LEVEL + .00001);
            result.put(at, new Cover(Math.max(1, (int) Math.ceil(roof / LEVEL - ground - 1e-5)), coveredArea));
        }
        return result;
    }

    /** The board's actual hex perimeter, counter-clockwise in model units, including its staggered recesses. */
    public static List<Point> boardOutline(int width, int height) {
        Set<Coords> border = new LinkedHashSet<>();
        for (int x = 0; x < width; x++) { border.add(new Coords(x, 0)); border.add(new Coords(x, height - 1)); }
        for (int y = 0; y < height; y++) { border.add(new Coords(0, y)); border.add(new Coords(width - 1, y)); }
        Map<Point, Point> edges = new LinkedHashMap<>();
        for (Coords at : border) {
            for (int corner = 0; corner < 6; corner++) {
                Coords neighbour = at.translated(HexTile.edgeDirection(corner));
                if (neighbour.getX() >= 0 && neighbour.getX() < width && neighbour.getY() >= 0 && neighbour.getY() < height) { continue; }
                int next = (corner + 1) % 6;
                edges.put(new Point(HexTile.cornerX(at, corner, HexTile.MODEL_WIDTH), HexTile.cornerY(at, corner, HexTile.HEIGHT), 0),
                      new Point(HexTile.cornerX(at, next, HexTile.MODEL_WIDTH), HexTile.cornerY(at, next, HexTile.HEIGHT), 0));
            }
        }
        List<Point> result = new ArrayList<>();
        Point first = edges.keySet().iterator().next(), point = first;
        do { result.add(point); point = edges.get(point); } while (!point.equals(first));
        return List.copyOf(result);
    }

    /** Geometric structural area retained by the board; independent of half-hex gameplay coverage and decorative props. */
    public static double onBoardFraction(Coords anchor, BoardDecoration object, int width, int height) {
        Path2D.Double path = new Path2D.Double();
        for (var helpers : List.of(placed(anchor, object, 0), surfaces(anchor, object, 0))) {
            helpers.forEach(helper -> helper.triangles().forEach(t -> triangle(path, t)));
        }
        Area board = polygon(boardOutline(width, height));
        if (board.contains(path.getBounds2D())) { return 1; }
        Area footprint = new Area(path);
        double total = area(footprint);
        if (total == 0) { return 0; }
        footprint.intersect(board);
        return area(footprint) / total;
    }

    /** Nonzero winding unions the projected triangles in one sweep; normalize winding so back faces cannot cancel. */
    private static void triangle(Path2D.Double path, Triangle t) {
        Point a = t.a(), b = t.b(), c = t.c();
        double cross = (b.x() - a.x()) * (c.y() - a.y()) - (b.y() - a.y()) * (c.x() - a.x());
        if (cross == 0) { return; }
        if (cross < 0) { Point swap = b; b = c; c = swap; }
        path.moveTo(a.x(), a.y()); path.lineTo(b.x(), b.y()); path.lineTo(c.x(), c.y()); path.closePath();
    }

    /** Largest projected top area within one hex; floating point seam tolerances still make exact ties choose taller. */
    public static double dominant(Map<Double, Area> roofs, Area cell) {
        return dominant(roofs, cell, Double.NEGATIVE_INFINITY);
    }

    private static double dominant(Map<Double, Area> roofs, Area cell, double above) {
        double largest = -1, roof = 0, tolerance = area(cell) * 1e-6;
        for (var cap : roofs.entrySet().stream().sorted(Map.Entry.comparingByKey(Comparator.reverseOrder())).toList()) {
            if (cap.getKey() <= above) { continue; }
            Area intersection = new Area(cap.getValue()); intersection.intersect(cell);
            double size = area(intersection);
            if (size > largest + tolerance) { largest = size; roof = cap.getKey(); }
        }
        return roof;
    }

    public static Area polygon(List<Point> points) {
        Path2D.Double path = new Path2D.Double();
        path.moveTo(points.getFirst().x(), points.getFirst().y());
        for (int i = 1; i < points.size(); i++) { path.lineTo(points.get(i).x(), points.get(i).y()); }
        path.closePath();
        return new Area(path);
    }

    public static Area hex(Coords at) {
        List<Point> points = new ArrayList<>();
        for (int i = 0; i < 6; i++) { points.add(new Point(HexTile.cornerX(at, i, HexTile.MODEL_WIDTH), HexTile.cornerY(at, i, HexTile.HEIGHT), 0)); }
        return polygon(points);
    }

    public static double area(Area shape) {
        double[] p = new double[6]; double sum = 0, firstX = 0, firstY = 0, x = 0, y = 0;
        for (var it = shape.getPathIterator(null); !it.isDone(); it.next()) {
            switch (it.currentSegment(p)) {
                case PathIterator.SEG_MOVETO -> { firstX = x = p[0]; firstY = y = p[1]; }
                case PathIterator.SEG_LINETO -> { sum += x * p[1] - p[0] * y; x = p[0]; y = p[1]; }
                case PathIterator.SEG_CLOSE -> sum += x * firstY - firstX * y;
                default -> { }
            }
        }
        return Math.abs(sum) * .5;
    }

    private record Cut(long x, long y) {
        static Cut at(Point a, Point b, double z) {
            double t = (z - a.z()) / (b.z() - a.z());
            return new Cut(Math.round((a.x() + t * (b.x() - a.x())) * 1000), Math.round((a.y() + t * (b.y() - a.y())) * 1000));
        }
    }

    /** Cross-section of closed authored solids, retaining courtyards and changing floor outlines. */
    public static Area section(List<Solid> solids, double z) {
        Area result = new Area();
        for (Solid solid : solids) {
            Map<Cut, Set<Cut>> edges = new LinkedHashMap<>();
            for (Triangle t : solid.triangles()) {
                List<Point> points = List.of(t.a(), t.b(), t.c()); List<Cut> cuts = new ArrayList<>();
                for (int i = 0; i < 3; i++) {
                    Point a = points.get(i), b = points.get((i + 1) % 3);
                    if ((a.z() > z) != (b.z() > z)) { cuts.add(Cut.at(a, b, z)); }
                }
                if (cuts.size() != 2 || cuts.get(0).equals(cuts.get(1))) { continue; }
                edges.computeIfAbsent(cuts.get(0), ignored -> new LinkedHashSet<>()).add(cuts.get(1));
                edges.computeIfAbsent(cuts.get(1), ignored -> new LinkedHashSet<>()).add(cuts.get(0));
            }
            Path2D.Double path = new Path2D.Double(Path2D.WIND_EVEN_ODD);
            for (Cut start : edges.keySet()) {
                while (!edges.get(start).isEmpty()) {
                    Cut current = start; path.moveTo(start.x() / 1000.0, start.y() / 1000.0);
                    do {
                        if (edges.get(current).isEmpty()) { break; }
                        Cut next = edges.get(current).iterator().next(); edges.get(current).remove(next); edges.get(next).remove(current);
                        current = next; path.lineTo(current.x() / 1000.0, current.y() / 1000.0);
                    } while (!current.equals(start));
                    if (current.equals(start)) { path.closePath(); }
                }
            }
            result.add(new Area(path));
        }
        return result;
    }
}
