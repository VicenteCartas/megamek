/* Copyright (C) 2026 The MegaMek Team. SPDX-License-Identifier: GPL-3.0-or-later */
package megamek.client.ui.clientGUI.boardview.gpu;

import static org.lwjgl.vulkan.VK11.VK_BUFFER_USAGE_TRANSFER_DST_BIT;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import javax.swing.SwingUtilities;

import megamek.client.ui.boardeditor.BoardEditorSession;
import megamek.client.ui.boardeditor.BoardEditorSession.Action;
import megamek.client.ui.boardeditor.BoardEditorSession.Command;
import megamek.common.Hex;
import megamek.common.NuclearDetonation;
import megamek.common.ResolvedAttack;
import megamek.common.board.Board;
import megamek.common.board.Coords;
import megamek.common.board.HexStructure;
import megamek.common.units.Targetable;
import megamek.common.units.UnitLocation;
import megamek.common.util.BoardUtilities;
import org.megamek.render.vulkan.VulkanBuffer;
import org.megamek.render.vulkan.VulkanTarget;

/** Real editor publications through playback, worker preparation and the camera, depth and shadow passes. */
final class VulkanFallCheck {
    private static final int SIZE = 320;
    private static final Coords CENTER = new Coords(3, 3);
    private static final Coords OTHER = new Coords(5, 3);
    private static final Coords WOODS = new Coords(1, 3);
    private final BoardCamera camera = new BoardCamera();
    private final VulkanScene.EditCache cache = new VulkanScene.EditCache();
    private final VulkanPlayback timeline = new VulkanPlayback();
    private final BoardSource.Frame before, destroyed, after;
    /** What is about to fall when it falls in place, and all that the board has ready to. */
    private final HexStructure struck;
    private final Set<HexStructure> armed;
    private final int expectedSites;
    /** Whether the middle of the picture shows what stands over the fall. */
    private final boolean covered;
    private int step;
    private float roof;
    private ByteBuffer settled;
    /** For the board armed for a shot (inPlace). */
    private final VulkanFallClock clock = new VulkanFallClock();
    private VulkanFalls.Source fallen;

    private VulkanFallCheck(BoardSource.Frame before, BoardSource.Frame destroyed, HexStructure struck, Set<HexStructure> armed,
          int expectedSites, boolean covered) {
        this.before = before;
        this.destroyed = destroyed;
        this.struck = struck;
        this.armed = armed;
        this.expectedSites = expectedSites;
        this.covered = covered;
        after = destroyed.withTimeline(List.of());
    }

    private static VulkanFallCheck setup(boolean district) {
        var editor = new BoardEditorSession();
        var cells = new Hex[49];
        var sites = new HashSet<Coords>();
        // Collapse the western block together, leaving the grove and the separate eastern building intact.
        for (int i = 0; i < cells.length; i++) {
            cells[i] = new Hex(0);
            var at = new Coords(i % 7, i / 7);
            if (district && at.getX() <= CENTER.getX() && !at.equals(WOODS)) { sites.add(at); }
        }
        sites.add(CENTER);
        for (var at : sites) {
            int exits = 0;
            for (int dir = 0; dir < 6; dir++) {
                if (sites.contains(at.translated(dir))) { exits |= 1 << dir; }
            }
            cells[at.getY() * 7 + at.getX()] = building(exits);
        }
        cells[OTHER.getY() * 7 + OTHER.getX()] = building(0);
        cells[WOODS.getY() * 7 + WOODS.getX()] = new Hex(0, "woods:2", "");
        var board = new Board();
        board.newData(7, 7, cells, null);
        editor.open(board, null);
        try (var source = new GpuMapSource(editor.game(), null, editor)) {
            long generation = source.takeFrame().boardGeneration();
            source.editorCommand(new Command(Action.SELECT_AT, "3,3", ""), generation);
            var initial = source.takeFrame();
            source.editorCommand(new Command(Action.DESTROYED, district ? "structure" : "", "true"), generation);
            return new VulkanFallCheck(initial, source.takeFrame(), building(CENTER),
                  Set.of(building(CENTER), building(OTHER), building(CENTER.translated(0))), sites.size(), false);
        }
    }

    private static HexStructure building(Coords at) { return new HexStructure(at, 0, false); }

    /**
     * An authored building of two hexes with a walkable surface over the first: that surface falls and the building stands,
     * the building falls and the surface stands ({@code fallen} says which), or both.
     */
    private static VulkanFallCheck surface(Boolean fallen) {
        var editor = new BoardEditorSession();
        editor.open(Board.createEmptyBoard(7, 7), null);
        editor.command(new Command(Action.ASSET, "buildings/debug/debug-surface"), null);
        editor.pointer(CENTER, 0, 0, false);
        editor.finishStroke();
        var board = BoardUtilities.resize(editor.board(), 0, 0, 0, 0);
        var before = frame(board);
        for (boolean deck : new boolean[] { false, true }) {
            if (fallen == null || fallen == deck) { board.collapseBuilding(deck ? board.getBridgeAt(CENTER) : board.getBuildingAt(CENTER), CENTER); }
        }
        var after = frame(board).scene();
        var events = List.<BoardScene.Animation>of(BoardScene.TileTransition.of(before.scene(), after, at -> null), new BoardScene.SceneUpdate(after));
        var deck = new HexStructure(CENTER, 0, true);
        return new VulkanFallCheck(before, before.withScene(after).withTimeline(events), fallen != null && fallen ? deck : building(CENTER),
              Set.of(deck, building(CENTER), building(CENTER.translated(5))), fallen == null ? 2 : 1, fallen != null && !fallen);
    }

    private static BoardSource.Frame frame(Board board) {
        var editor = new BoardEditorSession();
        editor.open(board, null);
        try (var source = new GpuMapSource(editor.game(), null, editor)) { return source.takeFrame(); }
    }

    private static Hex building(int exits) {
        return new Hex(0, "building:2:" + exits + ";bldg_elev:4;bldg_cf:40;pavement:1", "");
    }

    static void verify(String device, boolean offsets) throws Exception {
        VulkanBridgeFallCheck.verify();
        verify(device, offsets, () -> setup(false), 150);
        verify(device, offsets, () -> setup(true), 38);
        inPlace(device, offsets, () -> setup(true), false);
        for (Boolean deck : new Boolean[] { true, false, null }) { verify(device, offsets, () -> surface(deck), 70); }
        for (boolean deck : new boolean[] { true, false }) { inPlace(device, offsets, () -> surface(deck), true); }
        System.out.println("Verified Vulkan bridge fragments, strike timing, single and mass collapse, a surface and its building each alone, in place too, pause and skip");
    }

    private static VulkanFallCheck onSwing(Callable<VulkanFallCheck> setup) throws Exception {
        var task = new FutureTask<>(setup);
        SwingUtilities.invokeAndWait(task);
        return task.get();
    }

    private static void verify(String device, boolean offsets, Callable<VulkanFallCheck> setup, float zoom) throws Exception {
        var check = onSwing(setup);
        if (check.woods()) { check.front(); }
        view(check.camera, zoom, false);
        VulkanBoardSession.run(device, null, VulkanTarget.Mode.READBACK, check.camera, ignored -> check.load(),
              false, offsets, null, check::sample);
    }

    private static void view(BoardCamera camera, float zoom, boolean isometric) {
        camera.resize(SIZE, SIZE);
        camera.setPerspective(false);
        camera.setIsometric(isometric);
        camera.camera.zoom = BoardGeometry.width() / zoom;
        camera.center(BoardGeometry.center(CENTER, 0));
    }

    /**
     * A board armed for the shots to come (VulkanFalls#capture) looks like any other until one lands. That one's structure
     * then falls without new terrain, and leaves the ruins and the ground that terrain built without it shows: only the
     * light baked into the ground still knows the building. The debris lies there through every board that follows.
     */
    private static void inPlace(String device, boolean offsets, Callable<VulkanFallCheck> setup, boolean isometric) throws Exception {
        var check = onSwing(setup);
        view(check.camera, 38, isometric);
        VulkanBoardSession.run(device, null, VulkanTarget.Mode.READBACK, check.camera, ignored -> check.arm(),
              false, offsets, null, check::strike);
    }

    private VulkanScene.Revision arm() {
        timeline.accept(before, 0, true);
        var terrain = BoardScene.Landscape.of(clock.present(before.scene()), timeline.atmosphere(), timeline.landscape());
        var request = new VulkanScene.Load(terrain, camera, timeline.atmosphere(), null, false, BoardSwitches.BASE, false);
        if (step == 1) { request.armed = armed; }
        request.fallSource = fallen;
        return request.build(cache);
    }

    private boolean strike(VulkanBoardSession view) throws IOException {
        var board = view.board();
        timeline.installed(view);
        timeline.apply(board, true);
        board.falls().track(clock, 1);
        // The next board can start to build before this one's first frame.
        if (step == 2) { fallen = board.falls().source(board.picking().bridges()); }
        try (var buffer = new VulkanBuffer(view.gpu(), view.target().readbackBytes(), VK_BUFFER_USAGE_TRANSFER_DST_BIT, true)) {
            var now = copy(render(view, buffer));
            if (step == 0) {
                settled = now;
            } else if (step == 1) {
                if (!settled.equals(now)) { throw new AssertionError("Arming a board changed its picture"); }
                var scene = before.scene();
                var fall = BoardScene.TileTransition.collapse(scene, scene.tile(CENTER), struck.deck(), null);
                var target = new UnitLocation(-1, CENTER, 0, 0, scene.boardId());
                var result = new ResolvedAttack(new UUID(5, 6), ResolvedAttack.Kind.SHOT, target, target,
                      Targetable.TYPE_BUILDING, 0, "ISAC20", 0, true);
                clock.hit(new BoardScene.Combat(result, null, null, new BoardScene.Waypoint(CENTER, 0, 0), false, false, false,
                      null, List.of(fall)));
                clock.advance(.32, null, 0);
                var falling = copy(render(view, buffer));
                if (now.equals(falling) || !board.falls().source(board.picking().bridges()).moving().keySet()
                      .equals(Set.of(new VulkanFallClock.Key(struck)))) {
                    throw new AssertionError("Its own structure, and no other, falls as the shot lands");
                }
                clock.advance(20, null, 0);
                settled = copy(render(view, buffer));
                fallen = board.falls().source(board.picking().bridges());
            } else if (!shapes(settled).equals(shapes(now))) {
                throw new AssertionError("What fell in place differs from terrain built without it");
            }
        }
        return ++step < 4;
    }

    /** A picture's owners and depths. */
    private static ByteBuffer shapes(ByteBuffer picture) {
        int colour = Integer.BYTES * SIZE * SIZE;
        return picture.slice(colour, picture.remaining() - colour);
    }

    private VulkanScene.Revision load() {
        timeline.accept(switch (step) {
            case 0 -> before;
            case 1 -> destroyed;
            default -> after;
        }, 0, true);
        var request = new VulkanScene.Load(timeline.landscape(), camera, timeline.atmosphere(), null, false,
              BoardSwitches.BASE, false);
        if (timeline.collapsing()) { request.fallSource = timeline.fallSource(); }
        return request.build(cache);
    }

    private boolean sample(VulkanBoardSession view) throws IOException {
        var board = view.board();
        timeline.installed(view);
        if (!timeline.apply(board, true)) { throw new AssertionError("Editor revision could not be installed"); }
        int count = SIZE * SIZE, pixel = (count + SIZE) / 2;
        int depth = Float.BYTES * (2 * count + pixel);
        try (var buffer = new VulkanBuffer(view.gpu(), view.target().readbackBytes(),
              VK_BUFFER_USAGE_TRANSFER_DST_BIT, true)) {
            if (step == 1 && board.wideShadowPasses() != 0) {
                throw new AssertionError("Cast a board shadow before placing the falling pieces");
            }
            var initial = render(view, buffer);
            if (step == 1 && board.wideShadowPasses() != 1) {
                throw new AssertionError("Expected one board shadow on the first collapse frame");
            }
            if (initial.getInt(Integer.BYTES * (count + pixel)) != VulkanScene.id(board.scene(), CENTER)) {
                throw new AssertionError("Wrong owner at collapse step " + step);
            }
            if (step == 0) {
                roof = initial.getFloat(depth);
                if (woods()) { grove(board.falls().source(board.picking().bridges())); }
            } else if (step == 1) {
                if (!timeline.collapsing() || board.falls().pieces() < 2
                      || Math.abs(initial.getFloat(depth) - roof) > 1e-4f) {
                    throw new AssertionError("Destroyed skipped the original structure");
                }
                if (expectedSites > 1) { shockPlayback(view, buffer); }
                // A frame never plays more than a quarter of a second, and the dust of a tower comes only after that.
                tick(board, .32);
                tick(board, .32);
                // Its recording is read beside the frames.
                for (long start = System.nanoTime(); board.combat().cloudCount() == 0; render(view, buffer)) {
                    if (System.nanoTime() - start > 20e9) { throw new AssertionError("Missing collapse dust"); }
                }
                var falling = copy(render(view, buffer));
                int active = board.falls().source(board.picking().bridges()).moving().size();
                if (active != expectedSites) {
                    throw new AssertionError("Expected " + expectedSites + " sites in motion, got " + active);
                }
                if (covered && falling.getFloat(depth) != roof) { throw new AssertionError("What stands over the fall has moved"); }
                timeline.history.togglePaused();
                tick(board, .5);
                if (!falling.equals(render(view, buffer))) { throw new AssertionError("Paused collapse advanced"); }
                timeline.history.skip();
                tick(board, .1);
                settled = copy(render(view, buffer));
                if (settled.getFloat(depth) < roof == covered || !board.falls().clouds(timeline.atmosphere()).isEmpty()) {
                    throw new AssertionError("Skip did not reveal the settled pile");
                }
            } else if (board.falls().present() || !settled.equals(initial)) {
                throw new AssertionError("Collapse left colour, ID or depth after skip");
            }
        }
        return ++step < 3;
    }

    /** Skipping over the front must give the same poses, owners and shadows as watching it cross the district. */
    private void shockPlayback(VulkanBoardSession view, VulkanBuffer buffer) {
        var scene = before.scene();
        var strike = new NuclearDetonation(new UUID(3, 4), scene.boardId(), OTHER, 0, 100, 10, 5, 2);
        var loss = BoardScene.TileTransition.of(scene, after.scene(), at -> BoardScene.TileTransition.blast(strike, at));
        var event = new BoardScene.Detonation(strike, loss.collapses());
        var falls = view.board().falls();
        var clock = new VulkanFallClock();
        clock.strike(event);
        clock.present(after.scene());
        falls.track(clock, 1);
        var standing = copy(render(view, buffer));
        for (int i = 0; i < 8; i++) {
            clock.advance(.03125, null, 0);
            render(view, buffer);
        }
        var moving = copy(render(view, buffer));
        if (standing.equals(moving)) { throw new AssertionError("Blast did not reach the district"); }
        clock.clear();
        clock.strike(event);
        clock.present(after.scene());
        clock.advance(.25, null, 0);
        if (!moving.equals(render(view, buffer))) { throw new AssertionError("Throw depended on intervening frames"); }
    }

    /** Equivalent editor captures can enumerate the same grove in a different hash order in another JVM. */
    private static void grove(VulkanFalls.Source source) {
        var trees = new LinkedHashMap<>(source.standing());
        trees.keySet().removeIf(k -> k.tree() == null);
        if (trees.size() < 2) { throw new AssertionError("Expected overlapping tree models"); }
        var forward = new VulkanFalls.Source(source.scene(), source.bridges(), trees, source.moving());
        var reverse = new VulkanFalls.Source(source.scene(), source.bridges(), trees.reversed(), source.moving());
        var a = fallen(forward);
        var b = fallen(reverse);
        if (a.size() != b.size() || a.size() < 2) { throw new AssertionError("Missing falling tree models"); }
        for (int i = 0; i < a.size(); i++) {
            if (!Arrays.equals(a.get(i).mesh().unpack(), b.get(i).mesh().unpack())
                  || !Arrays.equals(a.get(i).mesh().order().unpack(), b.get(i).mesh().order().unpack())) {
                throw new AssertionError("Foliage draw order depends on capture map iteration");
            }
        }
    }

    private static List<VulkanModel> fallen(VulkanFalls.Source source) {
        var falls = new VulkanFalls();
        falls.capture(source.scene(), Set.of());
        var meshes = new ArrayList<VulkanModel>();
        falls.prepare(source, source.bridges(), new GpuAssets(), (mesh, ignored) -> meshes.add(mesh));
        return meshes;
    }

    private static ByteBuffer copy(ByteBuffer source) {
        return ByteBuffer.allocate(source.remaining()).order(source.order()).put(source.duplicate()).flip();
    }

    private static ByteBuffer render(VulkanBoardSession view, VulkanBuffer buffer) {
        return VulkanBoardPreview.render(view.board(), view.target(), view.commands(), buffer, 0);
    }

    private void tick(VulkanBoardRenderer board, double seconds) {
        timeline.accept(after, seconds, true);
        if (!timeline.apply(board, false)) { throw new AssertionError("Editor poses reloaded the board"); }
    }

    private boolean woods() { return before.scene().tile(WOODS).features().stream().anyMatch(BoardFeatures::cover); }

    /** The game may keep a doomed building until phase end. Its visual failure travels with the front. */
    private void front() {
        var scene = before.scene();
        var strike = new NuclearDetonation(new UUID(1, 2), scene.boardId(), CENTER, 0, 100, 10, 5, 2);
        var losses = List.of(CENTER, OTHER).stream().map(at -> BoardScene.TileTransition.collapse(scene,
              scene.tile(at), false, BoardScene.TileTransition.blast(strike, at))).toList();
        var trees = scene.tile(WOODS).features().stream().filter(BoardFeatures::cover).toList();
        var grove = new BoardScene.Detonation.Felled(WOODS, trees);
        var event = new BoardScene.Detonation(strike, losses, List.of(grove), null);
        var clock = new VulkanFallClock();
        clock.strike(event);
        var zero = new VulkanFallClock.Key(CENTER, null);
        var far = new VulkanFallClock.Key(OTHER, null);
        var tree = new VulkanFallClock.Key(WOODS, trees.getFirst());
        if (clock.get(far).time() <= clock.get(zero).time() || clock.get(tree).time() != clock.get(far).time()
              || clock.get(tree).burst()) { throw new AssertionError("Front did not reach the outer ring together"); }
        var hidden = clock.present(scene);
        if (!hidden.tile(CENTER).footing().equals(scene.tile(CENTER).footing())
              || hidden.tile(OTHER).features().stream().anyMatch(f -> f.kind() == BoardScene.FeatureKind.BUILDING)) {
            throw new AssertionError("Delayed collapse changed the footing or showed a doomed shell");
        }
        var original = clock.get(zero);
        clock.advance(.5, null, 0);
        clock.strike(event);
        if (clock.get(zero) != original) { throw new AssertionError("Duplicate strike restarted a collapse"); }
        clock.advance(30, null, 0);
        if (clock.get(zero) != original || Double.isFinite(original.cleared())) {
            throw new AssertionError("Debris disappeared before the rules supplied the ruin");
        }
        clock.present(after.scene());
        if (clock.get(zero).cleared() != clock.seconds() || Double.isFinite(clock.get(far).cleared())) {
            throw new AssertionError("The checkpoint must release only the pile it replaced");
        }
        clock.clear();
        clock.broken(new BoardScene.SceneUpdate(after.scene(), List.of(grove),
              new BoardScene.TileTransition.Hit(1, new BoardScene.Waypoint(CENTER, 0, 0))));
        if (!clock.get(tree).burst() || clock.get(tree).time() != 0 || clock.get(zero) != null) {
            throw new AssertionError("The ordinary hit should break only its marked trees on contact");
        }
    }
}
