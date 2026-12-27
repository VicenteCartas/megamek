/* Copyright (C) 2026 The MegaMek Team. SPDX-License-Identifier: GPL-3.0-or-later */
package megamek.client.ui.clientGUI.boardview.gpu;

import java.util.Arrays;

import org.megamek.render.FloatArray;
import org.megamek.render.IntArray;

/**
 * An indexed mesh at rest. A large board holds every ground chunk and model twice while it is packed for the
 * device, so each vertex keeps one bit per word that differs from its predecessor, then only those words.
 * Original bits survive, including packed material bits: the final draw and fingerprint see the same bytes
 * as an uncached load.
 */
final class VulkanPackedMesh {
    /** Corners in draw order. A mesh with few enough vertices needs only 16 bits for each. */
    record Order(char[] narrow, int[] wide) {
        static Order of(int[] indices, int count) {
            int highest = 0;
            for (int i = 0; i < count; i++) { highest = Math.max(highest, indices[i]); }
            if (highest > Character.MAX_VALUE) { return new Order(null, Arrays.copyOf(indices, count)); }
            var narrow = new char[count];
            for (int i = 0; i < count; i++) { narrow[i] = (char) indices[i]; }
            return new Order(narrow, null);
        }

        int size() { return narrow == null ? wide.length : narrow.length; }
        int get(int i) { return narrow == null ? wide[i] : narrow[i]; }
        long bytes() { return narrow == null ? 4L * wide.length : 2L * narrow.length; }

        int[] unpack() {
            var indices = new IntArray(size());
            append(indices, 0);
            return indices.items;
        }

        void append(IntArray indices, int base) {
            int[] target = indices.ensureCapacity(size());
            for (int i = 0; i < size(); i++) { target[indices.size++] = base + get(i); }
        }
    }

    private final int stride, count;
    private final float[] words;
    /** Null when the vertices have too little in common, or too many words each. */
    private final short[] changes;
    private final Order order;
    private float[] positions;

    VulkanPackedMesh(float[] vertices, int size, int stride, int[] indices, int corners) {
        this.stride = stride;
        count = size / stride;
        order = Order.of(indices, corners);
        var masks = new short[count];
        int kept = 0;
        for (int v = 0; v < count; v++) {
            int at = v * stride, mask = 0;
            for (int i = 0; i < stride; i++) {
                if (v == 0 || Float.floatToRawIntBits(vertices[at + i]) != Float.floatToRawIntBits(vertices[at + i - stride])) {
                    mask |= 1 << i;
                }
            }
            masks[v] = (short) mask;
            kept += Integer.bitCount(mask);
        }
        if (4L * kept + 2L * count >= 4L * size) {
            changes = null;
            words = Arrays.copyOf(vertices, size);
            return;
        }
        changes = masks;
        words = new float[kept];
        int out = 0;
        for (int v = 0; v < count; v++) {
            for (int m = Short.toUnsignedInt(masks[v]); m != 0; m &= m - 1) {
                words[out++] = vertices[v * stride + Integer.numberOfTrailingZeros(m)];
            }
        }
    }

    int floats() { return count * stride; }
    Order order() { return order; }

    long bytes() {
        return 4L * words.length + (changes == null ? 0 : 2L * changes.length) + order.bytes()
              + (positions == null ? 0 : 4L * positions.length);
    }

    /** A fresh copy on every call. */
    float[] unpack() {
        var vertices = new float[floats()];
        unpack(vertices, 0, stride);
        return vertices;
    }

    /** The first three words of each vertex. Picks and retained models share this copy. */
    float[] positions() {
        if (positions == null) {
            positions = new float[3 * count];
            unpack(positions, 0, 3);
        }
        return positions;
    }

    /** The board builder has already reserved the exact final counts. */
    void append(FloatArray vertices, IntArray indices) {
        order.append(indices, vertices.size / stride);
        unpack(vertices.ensureCapacity(floats()), vertices.size, stride);
        vertices.size += floats();
    }

    private void unpack(float[] target, int at, int width) {
        if (changes == null) {
            for (int v = 0; v < count; v++) { System.arraycopy(words, v * stride, target, at + v * width, width); }
            return;
        }
        int read = 0;
        for (int v = 0; v < count; v++, at += width) {
            if (v > 0) { System.arraycopy(target, at - width, target, at, width); }
            for (int m = Short.toUnsignedInt(changes[v]); m != 0; m &= m - 1, read++) {
                int word = Integer.numberOfTrailingZeros(m);
                if (word < width) { target[at + word] = words[read]; }
            }
        }
    }
}
