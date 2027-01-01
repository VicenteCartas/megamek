/* Copyright (C) 2026 The MegaMek Team. SPDX-License-Identifier: GPL-3.0-or-later */
package megamek.client.ui.clientGUI.boardview.gpu;

import static megamek.client.ui.toolkit.UiKit.text;

import java.util.List;
import java.util.Map;

import megamek.client.ui.toolkit.UiKit;
import megamek.client.ui.toolkit.UiTheme;
import megamek.client.ui.widgets.Actor;
import megamek.client.ui.widgets.Group;
import megamek.client.ui.widgets.Label;
import megamek.client.ui.widgets.Table;
import megamek.client.ui.widgets.Touchable;
import megamek.common.board.Coords;
import org.megamek.render.math.Rectangle;
import org.megamek.render.math.Vector2;
import org.megamek.render.math.Vector3;

/** Projected facing and flight feedback. Only the facing ring accepts input on the board. */
final class GpuMovementOverlay implements GpuHud.Component {
    /** How far the fly-off tag stands above the hex the flight leaves the map from, clear of its exit arrow. */
    private static final float FLY_OFF_LIFT = 22;

    private final GpuHudState state;
    private final GpuBoardSource source;
    private final BoardCamera camera;
    private final GpuNameplates nameplates;
    private final Group root = new Group();
    private final GpuFacingRing ring;
    /** Where a flight's owed hexes leave the map, an amber tag: "FLIES OFF · 18 HEXES UNUSED". */
    private final Table flyOff = new Table();
    private final Label flyOffLabel;
    private GpuHud.Inputs inputs;
    private Ghost ghost;
    private Rectangle coastBounds;

    GpuMovementOverlay(GpuHudKit kit, GpuBoardSource source, GpuHudState state, BoardCamera camera,
          GpuNameplates nameplates) {
        this.state = state;
        this.source = source;
        this.camera = camera;
        this.nameplates = nameplates;
        UiKit ui = kit.ui;
        root.setName("movement");
        root.setTransform(false);
        root.setTouchable(Touchable.childrenOnly);
        ring = new GpuFacingRing(ui, root, source, camera);
        flyOff.setName("movement-fly-off-box");
        flyOff.setBackground(ui.skin.getDrawable("deploy-tag"));
        flyOff.setTouchable(Touchable.disabled);
        flyOff.add(ui.icon("fly-off", 12, UiTheme.AMBER)).padRight(5);
        flyOffLabel = ui.label("", "hud-button", 10, UiTheme.AMBER);
        flyOffLabel.setName("movement-fly-off");
        flyOff.add(flyOffLabel);
        flyOff.setVisible(false);
        root.addActor(flyOff);
    }

    @Override
    public Actor actor() {
        return root;
    }

    @Override
    public void update(GpuHud.Inputs inputs) {
        this.inputs = inputs;
        showFlyOff(inputs);
        ghost = ghost(inputs);
        coastBounds = null;
        GpuMovePlan.Snapshot move = inputs.frame().panels().move();
        boolean flight = move.traits().flight() != null && !move.setsUpEntry();
        GpuFlight flying = move.traits().flight();
        boolean useRing = GpuFacingRing.covers(inputs.frame());
        ring.beginFrame(inputs.frame());
        if (ghost == null) {
            return;
        }
        if (!ghost.home() && inputs.view().hoveredUnit() != move.entityId()) {
            // A ghost over the unit's own hex (an Immelmann's climb) would read through any of the tag: it hides.
            boolean over = !(flight && flying.vector()) && !move.route().isEmpty()
                  && move.route().getLast().coords().equals(position(inputs, move));
            nameplates.yieldTo(move.entityId(), new Rectangle(ghost.ground().x - ghost.width() / 2, ghost.ground().y,
                  ghost.width(), ghost.height()), over || flight && useRing ? 0 : GpuNameplates.YIELDED_TAG_OPACITY);
        }
        if (flying != null && flying.vector() && flying.space().plan() != null) {
            clearVector(inputs, move.entityId(), flying.space());
        }
        if (useRing && move.facingMatters()) {
            float top = ring.show(inputs, state, ghost.coords(), ghost.level(), move.facing());
            if (ghost.home()) {
                nameplates.clearRing(move.entityId(), inputs.view().unitHeads().get(move.entityId()), top);
            }
        }
    }

    /** The unit's hex on the board now, or null off it. */
    private static Coords position(GpuHud.Inputs inputs, GpuMovePlan.Snapshot move) {
        GpuBattleStatus.UnitStatus unit = GpuHudState.unit(inputs.frame().status(), move.entityId());
        return unit == null ? null : unit.position();
    }

    private record Ghost(Coords coords, float level, Vector2 ground, float width, float height, boolean tactical,
          boolean home) {
    }

    private void clearVector(GpuHud.Inputs inputs, int unitId, GpuFlight.Space space) {
        var scene = inputs.frame().scene();
        var start = scene.tile(space.plan().origin());
        var end = scene.tile(space.end());
        if (start == null || end == null) {
            return;
        }
        Vector2 origin = screen(inputs, start, ghost.level());
        Vector2 target = screen(inputs, end, ghost.level());
        if (space.changed() && !space.plan().offBoard()) {
            var tile = scene.tile(space.plan().unpowered());
            Vector2 coast = tile == null ? null : screen(inputs, tile, ghost.level());
            if (coast != null) {
                coastBounds = vectorBounds(coast);
                if (space.end().equals(space.plan().origin())) {
                    target = coast;
                }
            }
        }
        if (origin != null && target != null && target.y > origin.y) {
            nameplates.clearVector(unitId, inputs, origin, target, hexWidth());
        }
    }

    private float hexWidth() {
        return BoardGeometry.width() / camera.camera.zoom * root.getParent().getWidth() / camera.camera.viewportWidth;
    }

    private Rectangle vectorBounds(Vector2 center) {
        float width = hexWidth();
        return new Rectangle(center.x - width / 2, center.y - width / 2, width, width);
    }

    /** Stage-space obstacles and base heights for movement checks, after the ring and nameplates have settled. */
    void movementBounds(List<Rectangle> occupied, Map<Coords, Float> bases) {
        nameplates.addBounds(occupied, 1);
        for (BoardScene.Unit unit : inputs.frame().scene().units()) {
            Rectangle rect = inputs.view().unitRects().get(unit.id());
            if (rect != null) {
                var at = unit.location();
                float base = unit.id() == inputs.frame().panels().move().entityId()
                      ? checkBase(at.coords(), at.elevation(), rect.y) : rect.y;
                bases.merge(at.coords(), base, Math::min);
                occupied.add(rect);
            }
        }
        if (ghost != null) {
            if (coastBounds != null) {
                occupied.add(coastBounds);
                occupied.add(vectorBounds(ghost.ground()));
            }
            float bottom = ghost.ground().y - (ghost.tactical() ? ghost.height() / 2 : 0);
            bases.merge(ghost.coords(), checkBase(ghost.coords(), ghost.level(), bottom), Math::min);
            occupied.add(new Rectangle(ghost.ground().x - ghost.width() / 2, bottom, ghost.width(), ghost.height()));
            ring.addBounds(occupied);
        }
    }

    /** In isometric view the unit rectangle ends at the ground point, not the near edge of its footprint. */
    private float checkBase(Coords coords, float level, float bottom) {
        BoardScene.Tile tile = inputs.frame().scene().tile(coords);
        if (tile == null || camera == null || root.getParent() == null) {
            return bottom;
        }
        float scale = root.getParent().getHeight() / camera.camera.viewportHeight;
        float z = screenZ(inputs, tile, level);
        Vector3 corner = new Vector3();
        Vector3 projected = new Vector3();
        for (int i = 0; i < 6; i++) {
            BoardGeometry.corner(corner, coords, 0, i).z = z;
            if (BoardCamera.project(camera.camera, corner, projected)) {
                bottom = Math.min(bottom, projected.y * scale);
            }
        }
        return bottom;
    }

    /**
     * The destination's ghost this frame, or the unit itself before it has a route, or null while there is nothing to
     * confirm: not the player's movement turn, a dialog or the forces overview over the board, no planned unit on the
     * shown board (or a walk-on unit not yet entered), the point off screen, or MegaMek's Done (Hold position without
     * a route) not enabled.
     */
    private Ghost ghost(GpuHud.Inputs inputs) {
        BoardScene scene = inputs.frame().scene();
        GpuBattleStatus.Snapshot status = inputs.frame().status();
        GpuMovePlan.Snapshot move = inputs.frame().panels().move();
        GpuBoardSource.WalkOnEntry entry = source == null ? null : source.walkOnEntry();
        boolean settingUp = entry != null && entry.unitId() == move.entityId()
              && entry.stage() == GpuBoardSource.EntryStage.SETTING_UP;
        if (scene == null || camera == null || inputs.dialog() != null || state.overview || !status.myTurn()
              || !status.phase().isMovement() || state.turnLocked(status) || !move.active()
              || !move.planner() && move.traits().flight() == null && !settingUp
              || move.holdingRemaining() > 0 || move.attacks().shown() != null) {
            return null;
        }
        GpuBattleStatus.UnitStatus unit = GpuHudState.unit(status, move.entityId());
        boolean onBoard = unit != null && unit.position() != null && unit.boardId() == scene.boardId();
        boolean flight = move.traits().flight() != null;
        Coords coords;
        float level;
        boolean home;
        if (!settingUp && flight && move.traits().flight().vector()) {
            BoardScene.Unit drawn = drawn(scene, move.entityId());
            if (drawn == null || !onBoard || move.traits().entering()) { return null; }
            coords = move.traits().flight().space().end();
            level = drawn.location().elevation();
            home = coords.equals(unit.position());
        } else if (move.route().isEmpty()) {
            BoardScene.Unit drawn = drawn(scene, move.entityId());
            BoardScene.Command hold = command(move.traits().converting() ? doneId() : holdId());
            if (move.traits().entering() || !onBoard || drawn == null || hold == null
                  || !hold.enabled() && !flight) {
                return null;
            }
            coords = drawn.location().coords();
            level = drawn.location().elevation();
            home = true;
        } else {
            GpuMovePlan.Step last = move.route().getLast();
            BoardScene.Command done = command(doneId());
            if (last.boardId() != scene.boardId() || done == null || !done.enabled() && !flight) {
                return null;
            }
            coords = last.coords();
            level = last.level();
            // A flight's ghost that climbs or dives in place (an Immelmann, a Split-S) hangs over the unit, not on it.
            BoardScene.Unit drawn = flight ? drawn(scene, move.entityId()) : null;
            home = onBoard && coords.equals(unit.position())
                  && (drawn == null || Math.abs(drawn.location().elevation() - level) < .5f);
        }
        BoardScene.Tile tile = scene.tile(coords);
        Vector2 point = tile == null ? null : screen(inputs, tile, level);
        if (point == null) {
            return null;
        }
        Rectangle rect = inputs.view().unitRects().get(move.entityId());
        return new Ghost(coords, level, point, rect == null ? 0 : rect.width, rect == null ? 0 : rect.height,
              inputs.view().tactical(), home);
    }

    private static float screenZ(GpuHud.Inputs inputs, BoardScene.Tile tile, float level) {
        return inputs.view().tactical() || level == tile.elevation()
              ? BoardGeometry.surfaceZ(tile) : level * BoardGeometry.level();
    }

    /**
     * The point at {@code level} over {@code tile} in the HUD's coordinates (y up), on its surface in the Tactical View
     * or at its own level; null off screen.
     */
    private Vector2 screen(GpuHud.Inputs inputs, BoardScene.Tile tile, float level) {
        Coords coords = tile.coords();
        Vector3 world = new Vector3(BoardGeometry.centerX(coords), BoardGeometry.centerY(coords),
              screenZ(inputs, tile, level));
        Actor parent = root.getParent();
        Vector2 point = GpuNameplates.project(camera.camera, world);
        if (point == null || parent == null || parent.getWidth() <= 0) {
            return null;
        }
        return point.scl(parent.getWidth() / camera.camera.viewportWidth,
              parent.getHeight() / camera.camera.viewportHeight);
    }

    /**
     * The fly-off tag over the hex where the acting flight's owed hexes leave the map, in the player's own movement
     * turn while no dialog or forces overview covers the board.
     */
    private void showFlyOff(GpuHud.Inputs inputs) {
        BoardScene scene = inputs.frame().scene();
        GpuBattleStatus.Snapshot status = inputs.frame().status();
        GpuMovePlan.Snapshot move = inputs.frame().panels().move();
        GpuFlight flight = move.active() ? move.traits().flight() : null;
        GpuFlight.Exit exit = flight == null || move.traits().entering() ? null : flight.exit();
        BoardScene.Tile tile = exit == null || scene == null ? null : scene.tile(exit.from());
        GpuBattleStatus.UnitStatus unit = GpuHudState.unit(status, move.entityId());
        boolean shown = tile != null && camera != null && inputs.dialog() == null && !state.overview
              && status.myTurn() && status.phase().isMovement() && !state.turnLocked(status) && unit != null
              && unit.boardId() == scene.boardId();
        Vector2 point = null;
        if (shown) {
            BoardScene.Unit drawn = drawn(scene, move.entityId());
            float level = !move.route().isEmpty() ? move.route().getLast().level()
                  : drawn == null ? tile.elevation() : drawn.location().elevation();
            point = screen(inputs, tile, level);
        }
        flyOff.setVisible(point != null);
        if (point == null) {
            return;
        }
        flyOffLabel.setText(UiTheme.upper(text("GpuBoard.hud.flight.tag", exit.unused())));
        flyOff.pack();
        flyOff.setPosition(Math.round(point.x - flyOff.getWidth() / 2), Math.round(point.y + FLY_OFF_LIFT));
    }

    /** The scene's unit {@code id} (its first part), or null. */
    private static BoardScene.Unit drawn(BoardScene scene, int id) {
        for (BoardScene.Unit unit : scene.units()) {
            if (unit.id() == id) {
                return unit;
            }
        }
        return null;
    }

    /** The dock's Hold position: the skip, or Done for a walked-on unit without a route. */
    private String holdId() {
        return inputs == null ? "" : inputs.frame().panels().phase().holdId(inputs.frame().panels().move());
    }

    private String doneId() {
        return inputs == null ? "" : inputs.frame().panels().phase().doneId();
    }

    private BoardScene.Command command(String id) {
        BoardScene scene = inputs == null ? null : inputs.frame().scene();
        if (scene == null || id == null || id.isEmpty()) {
            return null;
        }
        for (BoardScene.Command command : scene.commands()) {
            if (command.id().equals(id)) {
                return command;
            }
        }
        return null;
    }
}
