/* Copyright (C) 2026 The MegaMek Team. SPDX-License-Identifier: GPL-3.0-or-later */
package megamek.client.ui.clientGUI.boardview.gpu;

import org.megamek.render.math.Matrix4;

/** One render-owned camera retaining the same pose when its projection changes. */
final class BoardProjectionCamera extends Camera {
    /** How far the orbit pivot lies ahead along the view; BoardCamera sets it as it places the camera. */
    float pivotDepth;

    /** The view being drawn: its axes and scale, the pixels of its scene, and its offset. */
    final float[] held = new float[13];
    /** Whole pixels it was moved by since. */
    int panX, panY;
    /** Whether it has been turning or zooming for a few frames, or shakes from an impact. */
    boolean restless;
    private int turned;
    private boolean shaken;
    private float drawnX, drawnY;

    BoardProjectionCamera() { fieldOfView = BoardCamera.DEFAULT_FIELD_OF_VIEW; }

    /**
     * The perspective camera's distance from its orbit pivot: where its field of view spans as many world units per
     * pixel as the orthographic zoom does. Both projections then show the pivot's plane at one scale, so switching
     * between them or changing the field of view does not jump the view in or out.
     */
    float distance() {
        return viewportHeight * zoom / (2 * (float) Math.tan(Math.toRadians(fieldOfView / 2)));
    }

    @Override
    public void update(boolean updateFrustum) {
        update(updateFrustum, 0, 0);
    }

    /** Move the projected scene by screen pixels, at every depth. A normal update restores the camera. */
    void update(boolean updateFrustum, float pixelsX, float pixelsY) {
        if (perspective) {
            projection.setToProjection(near, far, fieldOfView, viewportWidth / viewportHeight);
        } else {
            projection.setToOrtho(-viewportWidth * zoom / 2, viewportWidth * zoom / 2,
                  -viewportHeight * zoom / 2, viewportHeight * zoom / 2, near, far);
        }
        if (pixelsX != 0 || pixelsY != 0) {
            // Perspective clip w is -z. Orthographic clip w is one.
            float scale = perspective ? -2 : 2;
            projection.val[perspective ? Matrix4.M02 : Matrix4.M03] += scale * pixelsX / viewportWidth;
            projection.val[perspective ? Matrix4.M12 : Matrix4.M13] += scale * pixelsY / viewportHeight;
        }
        view.setToLookAt(direction, up);
        view.translate(-position.x, -position.y, -position.z);
        combined.set(projection);
        Matrix4.mul(combined.val, view.val);
        shaken = pixelsX != 0 || pixelsY != 0;
        if (!perspective && !shaken && holds()) {
            panX = pan(0);
            panY = pan(1);
        }
        if (updateFrustum) {
            invProjectionView.set(combined);
            Matrix4.inv(invProjectionView.val);
            updateFrustum();
        }
    }

    /**
     * The renderer draws this view now. While only its position changes it moves by whole pixels from here, so that a pan
     * shows the same pixels of the ground again (VulkanGroundStore). The pose stays exact: nothing drifts, and a view that
     * turns, zooms or jumps is drawn just where it is.
     */
    void hold(int width, int height) {
        boolean changed = !shaken && (!holds() || held[9] != width || held[10] != height);
        turned = changed ? turned + 1 : 0;
        restless = shaken || turned > 3;
        if (shaken) { return; }
        drawnX = combined.val[Matrix4.M03];
        drawnY = combined.val[Matrix4.M13];
        if (!changed) { return; }
        for (int i = 0; i < 9; i++) { held[i] = combined.val[i / 3 * 4 + i % 3]; }
        held[9] = width;
        held[10] = height;
        held[11] = drawnX;
        held[12] = drawnY;
        panX = panY = 0;
    }

    /** Whether the view only moved since the last frame, by less than half a picture. A jump shows other ground. */
    private boolean holds() {
        for (int i = 0; i < 9; i++) {
            if (held[i] != combined.val[i / 3 * 4 + i % 3]) { return false; }
        }
        return Math.abs(combined.val[Matrix4.M03] - drawnX) < 1 && Math.abs(combined.val[Matrix4.M13] - drawnY) < 1;
    }

    private int pan(int axis) {
        int offset = Matrix4.M03 + axis;
        float pixels = .5f * held[9 + axis], moved = (combined.val[offset] - held[11 + axis]) * pixels;
        // An orbit first moves its pivot along the view. That is no pan, but leaves rounding errors here.
        if (Math.abs(moved) < .05f) { return 0; }
        int steps = Math.round(moved);
        float whole = held[11 + axis] + steps / pixels;
        projection.val[offset] += whole - combined.val[offset];
        combined.val[offset] = whole;
        return steps;
    }

    /** Editor previews and side views need both the pick inverse and frustum after positioning their camera. */
    static void updateForPicking(Camera camera) {
        camera.update(false);
        camera.invProjectionView.set(camera.combined).inv();
        camera.updateFrustum();
    }
}
