/* Copyright (C) 2026 The MegaMek Team. SPDX-License-Identifier: GPL-3.0-or-later */
package megamek.client.ui.clientGUI.boardview.gpu;

import megamek.client.ui.widgets.Actor;
import megamek.client.ui.widgets.Group;
import megamek.client.ui.widgets.Touchable;

/** Only facing is picked on the placed unit. The dock owns placement changes and confirmation. */
final class GpuDeploymentFacing implements GpuHud.Component {
    private final GpuNameplates nameplates;
    private final GpuHudState state;
    private final Group root = new Group();
    private final GpuFacingRing ring;

    GpuDeploymentFacing(GpuHudKit kit, GpuBoardSource source, GpuHudState state, GpuNameplates nameplates,
          BoardCamera camera) {
        this.nameplates = nameplates;
        this.state = state;
        root.setName("deployment");
        root.setTransform(false);
        root.setTouchable(Touchable.childrenOnly);
        ring = new GpuFacingRing(kit.ui, root, source, camera);
    }

    @Override
    public Actor actor() {
        return root;
    }

    @Override
    public void update(GpuHud.Inputs inputs) {
        var frame = inputs.frame();
        ring.beginFrame(frame);
        var status = frame.status();
        var scene = frame.scene();
        if (scene == null || inputs.dialog() != null || state.overview || !status.myTurn()
              || !status.phase().isDeployment() || state.turnLocked(status) || !GpuFacingRing.covers(frame)) {
            return;
        }
        var actor = GpuHudState.unit(status, status.actorId());
        var head = inputs.view().unitHeads().get(status.actorId());
        String done = frame.panels().phase().doneId();
        if (actor == null || !actor.turns() || actor.position() == null || actor.boardId() != scene.boardId()
              || head == null || scene.commands().stream().noneMatch(c -> c.id().equals(done) && c.enabled())) {
            return;
        }
        for (var unit : scene.units()) {
            if (unit.id() == actor.id()) {
                float top = ring.show(inputs, state, actor.position(), unit.location().elevation(), actor.facing());
                nameplates.clearRing(actor.id(), head, top);
                return;
            }
        }
    }
}
