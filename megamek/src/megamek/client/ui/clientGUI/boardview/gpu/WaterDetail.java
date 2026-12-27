/* Copyright (C) 2026 The MegaMek Team. SPDX-License-Identifier: GPL-3.0-or-later */
package megamek.client.ui.clientGUI.boardview.gpu;

import java.util.Random;
import java.util.concurrent.CompletableFuture;

/** Repeating wave gradients, foam, caustics and rainfall for the board materials. */
final class WaterDetail {
    static final int DETAIL_SIZE = 256;
    static final int RAIN_NOISE_SIZE = 64;

    private WaterDetail() {}

    /** The rain noise: the red channel is the puddle field; water borrows the independent green and blue noise. */
    static MaterialPixels rainNoisePixels() {
        byte[] pixels = new byte[RAIN_NOISE_SIZE * RAIN_NOISE_SIZE * 4];
        Random random = new Random(0x7261696eL);
        Random waterRandom = new Random(0x7761746572L);
        for (int i = 0; i < pixels.length; i += 4) {
            pixels[i] = (byte) random.nextInt(256);
            pixels[i + 1] = (byte) waterRandom.nextInt(256);
            pixels[i + 2] = (byte) waterRandom.nextInt(256);
            pixels[i + 3] = (byte) 255;
        }
        return new MaterialPixels(RAIN_NOISE_SIZE, RAIN_NOISE_SIZE, pixels);
    }

    /** The detail maps' RGBA bytes, the same for every terrain: computed once per process, on the common pool. */
    private static CompletableFuture<byte[]> detailPixels;

    /** Start once while the view is opening. Both renderers consume the same RGBA bytes. */
    static synchronized CompletableFuture<byte[]> prepareDetail() {
        if (detailPixels == null) { detailPixels = GpuAssets.pooled(WaterDetail::detailBytes); }
        return detailPixels;
    }

    /** The second detail layer, what free fall makes of water ({@link #curtainBytes}). */
    private static CompletableFuture<byte[]> curtainPixels;

    static synchronized CompletableFuture<byte[]> prepareCurtain() {
        if (curtainPixels == null) { curtainPixels = GpuAssets.pooled(WaterDetail::curtainBytes); }
        return curtainPixels;
    }

    /**
     * Falling water, tiling across the lip and in fall time: V grows down the fall. Red holds dense clumps, each a
     * bundle of filaments that gather in its head and part above it, where the air strips drops off; green the
     * same as a fine, even fleece; blue broad, soft veils; alpha scattered drops.
     */
    private static byte[] curtainBytes() {
        Random random = new Random(0x66616c6cL);
        float[] clumps = strands(random, 170, 9, 22, 125, .11f, 28);
        float[] fleece = strands(random, 900, 3, 7, 60, .10f, 28);
        float[] drops = strands(random, 1700, 1, 1, 9, .3f, 12);
        float[] veils = veils(random);
        byte[] rgba = new byte[DETAIL_SIZE * DETAIL_SIZE * 4];
        for (int i = 0; i < clumps.length; i++) {
            rgba[i * 4] = unorm8(clumps[i]);
            rgba[i * 4 + 1] = unorm8(fleece[i]);
            rgba[i * 4 + 2] = unorm8(veils[i]);
            rgba[i * 4 + 3] = unorm8(drops[i]);
        }
        return rgba;
    }

    /**
     * Clumps of falling drops as optical density. Each clump sheds its filaments upwards; every drop of a filament
     * is a short dash of its own fall. Sizes in texels: the widest half-width and the longest tail. The exposure draws
     * every drop out along its fall, as an eye or a camera sees it. A frozen instant looks like chips of paint.
     */
    private static float[] strands(Random random, int clumps, int filaments, float wide, float tail, float dense,
          int exposure) {
        int size = DETAIL_SIZE;
        float[] depth = new float[size * size];
        for (int k = 0; k < clumps; k++) {
            // Many small ones to each large one.
            float share = .25f + .75f * random.nextFloat() * random.nextFloat();
            float half = wide * share, drawn = tail * (.35f + .65f * random.nextFloat()) * (.5f + .5f * share);
            float x = random.nextFloat() * size, y = random.nextFloat() * size;
            for (int j = 0; j < filaments; j++) {
                float aside = (float) random.nextGaussian() * .5f, reach = drawn * (.3f + .7f * random.nextFloat());
                float bend = (random.nextFloat() - .5f) * half * .5f, phase = random.nextFloat() * 6;
                int drops = Math.max(1, Math.round(reach * .9f));
                for (int i = 0; i < drops; i++) {
                    float up = (float) Math.pow(random.nextFloat(), 1.7);
                    float middle = x + half * aside * (.35f + (float) Math.sqrt(up)) + bend * (float) Math.sin(phase + 3 * up)
                          + (float) random.nextGaussian() * .5f * (1 + 2 * up);
                    int column = (int) Math.floor(middle);
                    float t = middle - column;
                    int top = Math.round(y - up * reach + (float) random.nextGaussian() * 2);
                    int length = 2 + random.nextInt(6);
                    float strength = dense * (.4f + 1.2f * random.nextFloat()) * (1 - .55f * up);
                    for (int row = 0; row < length; row++) {
                        int at = Math.floorMod(top - row, size) * size;
                        depth[at + Math.floorMod(column, size)] += strength * (1 - t);
                        depth[at + Math.floorMod(column + 1, size)] += strength * t;
                    }
                }
            }
        }
        expose(depth, exposure);
        for (int i = 0; i < depth.length; i++) { depth[i] = 1 - (float) Math.exp(-depth[i]); }
        return depth;
    }

    /** Average every column over the exposure, twice, so that no drop starts or ends abruptly. */
    private static void expose(float[] depth, int exposure) {
        int size = DETAIL_SIZE;
        float[] column = new float[size];
        for (int pass = 0; pass < 2; pass++) {
            for (int x = 0; x < size; x++) {
                float sum = 0;
                for (int y = 0; y < size; y++) { column[y] = depth[y * size + x]; }
                for (int y = 0; y < exposure; y++) { sum += column[y]; }
                for (int y = 0; y < size; y++) {
                    depth[y * size + x] = sum / exposure;
                    sum += column[(y + exposure) % size] - column[y];
                }
            }
        }
    }

    /** Broad swells of a sheet: a few long waves on integer wave vectors, spread over the whole byte range. */
    private static float[] veils(Random random) {
        int size = DETAIL_SIZE;
        float[] result = new float[size * size];
        for (int wave = 0; wave < 26; wave++) {
            int kx = 1 + random.nextInt(7), ky = random.nextInt(9) - 4;
            double phase = random.nextDouble() * Math.PI * 2, amplitude = Math.pow(Math.hypot(kx, .7 * ky), -.8);
            for (int i = 0; i < result.length; i++) {
                result[i] += (float) (amplitude
                      * Math.cos(Math.PI * 2 * (kx * (i % size) + ky * (i / size)) / size + phase));
            }
        }
        float low = Float.POSITIVE_INFINITY, high = Float.NEGATIVE_INFINITY;
        for (float value : result) { low = Math.min(low, value); high = Math.max(high, value); }
        for (int i = 0; i < result.length; i++) { result[i] = (result[i] - low) / (high - low); }
        return result;
    }

    private static byte[] detailBytes() {
        int size = DETAIL_SIZE;
        float[] slopeX = new float[size * size], slopeY = new float[size * size];
        Random random = new Random(0x7761746572L);
        // Random-phase waves on integer wave vectors: a small wind-driven ripple spectrum that tiles in both
        // directions. Spread about one axis, the shader's downwind, crests run in short trains instead of bumps, yet
        // cross each other widely enough never to line up into ruled stripes.
        waves(random, 128, 3, 26, 2.2f, 1.3f, slopeX, slopeY);
        float[] foam = foam(random, size);
        float squared = 0;
        for (int i = 0; i < slopeX.length; i++) { squared += slopeX[i] * slopeX[i] + slopeY[i] * slopeY[i]; }
        // Three standard deviations fill the encoding; rarer, steeper facets saturate harmlessly.
        float range = 3 * (float) Math.sqrt(squared / (2 * slopeX.length));
        float low = Float.POSITIVE_INFINITY, high = Float.NEGATIVE_INFINITY;
        for (float value : foam) { low = Math.min(low, value); high = Math.max(high, value); }
        float[] caustics = caustics(random, size);
        byte[] rgba = new byte[size * size * 4];
        for (int i = 0; i < slopeX.length; i++) {
            rgba[i * 4] = unorm8(0.5f + 0.5f * slopeX[i] / range);
            rgba[i * 4 + 1] = unorm8(0.5f + 0.5f * slopeY[i] / range);
            // Contrast leaves foam free to break into patches instead of a uniform haze.
            float froth = (foam[i] - low) / (high - low);
            rgba[i * 4 + 2] = unorm8(froth * froth * (3 - 2 * froth));
            rgba[i * 4 + 3] = unorm8(caustics[i]);
        }
        return rgba;
    }

    /** Sums wave slopes as separable angle additions: two table lookups per wave and texel, no trigonometry. */
    private static void waves(Random random, int count, float shortest, float longest, float falloff, float spread,
          float[] slopeX, float[] slopeY) {
        int size = DETAIL_SIZE;
        float[] cosX = new float[size], sinX = new float[size], cosY = new float[size], sinY = new float[size];
        for (int wave = 0; wave < count; wave++) {
            // Log-uniform wave numbers, in cycles per tile, with amplitude falling off toward short ripples.
            double number = shortest * Math.pow(longest / shortest, random.nextDouble());
            // A wave and its opposite share one axis; spread is the half-angle around it, most waves near the axis.
            double angle = (random.nextDouble() + random.nextDouble() - 1) * spread;
            int kx = (int) Math.round(number * Math.cos(angle)), ky = (int) Math.round(number * Math.sin(angle));
            if (kx == 0 && ky == 0) { continue; }
            float amplitude = (float) Math.pow(Math.hypot(kx, ky), -falloff);
            double phase = random.nextDouble() * Math.PI * 2;
            for (int i = 0; i < size; i++) {
                double x = Math.PI * 2 * kx * i / size, y = Math.PI * 2 * ky * i / size + phase;
                cosX[i] = (float) Math.cos(x);
                sinX[i] = (float) Math.sin(x);
                cosY[i] = (float) Math.cos(y);
                sinY[i] = (float) Math.sin(y);
            }
            float gradientX = -amplitude * (float) (Math.PI * 2 * kx);
            float gradientY = -amplitude * (float) (Math.PI * 2 * ky);
            for (int y = 0; y < size; y++) {
                for (int x = 0; x < size; x++) {
                    float sine = sinX[x] * cosY[y] + cosX[x] * sinY[y];
                    slopeX[y * size + x] += gradientX * sine;
                    slopeY[y * size + x] += gradientY * sine;
                }
            }
        }
    }

    /**
     * Tiling gradient-noise fBm: soft, organic blobs with no preferred direction, so thresholded foam breaks into
     * rounded patches and strands instead of the diamonds that a few interfering plane waves would form.
     */
    private static float[] foam(Random random, int size) {
        float[] result = new float[size * size];
        float amplitude = 1;
        for (int cells = 8; cells <= 128; cells *= 2, amplitude *= 0.65f) {
            float[] gradientX = new float[cells * cells], gradientY = new float[cells * cells];
            for (int i = 0; i < gradientX.length; i++) {
                double angle = random.nextDouble() * Math.PI * 2;
                gradientX[i] = (float) Math.cos(angle);
                gradientY[i] = (float) Math.sin(angle);
            }
            float scale = cells / (float) size;
            for (int y = 0; y < size; y++) {
                int y0 = (int) (y * scale), y1 = (y0 + 1) % cells;
                float ty = y * scale - y0, sy = ty * ty * ty * (ty * (ty * 6 - 15) + 10);
                for (int x = 0; x < size; x++) {
                    int x0 = (int) (x * scale), x1 = (x0 + 1) % cells;
                    float tx = x * scale - x0, sx = tx * tx * tx * (tx * (tx * 6 - 15) + 10);
                    float a = gradientX[y0 * cells + x0] * tx + gradientY[y0 * cells + x0] * ty;
                    float b = gradientX[y0 * cells + x1] * (tx - 1) + gradientY[y0 * cells + x1] * ty;
                    float c = gradientX[y1 * cells + x0] * tx + gradientY[y1 * cells + x0] * (ty - 1);
                    float d = gradientX[y1 * cells + x1] * (tx - 1) + gradientY[y1 * cells + x1] * (ty - 1);
                    float top = a + (b - a) * sx, bottom = c + (d - c) * sx;
                    result[y * size + x] += amplitude * (top + (bottom - top) * sy);
                }
            }
        }
        return result;
    }

    /**
     * A tiling network of focused light: bright where two warped Voronoi cells meet. Two drifting copies are
     * combined by their minimum in the shader, so the web re-forms continuously like light under moving ripples.
     */
    private static float[] caustics(Random random, int size) {
        int cells = 8;
        float cell = size / (float) cells;
        float[] pointX = new float[cells * cells], pointY = new float[cells * cells];
        for (int i = 0; i < pointX.length; i++) {
            pointX[i] = (i % cells + 0.15f + 0.7f * random.nextFloat()) * cell;
            pointY[i] = (i / cells + 0.15f + 0.7f * random.nextFloat()) * cell;
        }
        float[] result = new float[size * size];
        for (int y = 0; y < size; y++) {
            for (int x = 0; x < size; x++) {
                // A gentle periodic warp bends the straight cell borders into rounded filaments.
                float wx = x + 0.22f * cell * (float) Math.sin(Math.PI * 2 * (2 * y / (double) size + 0.13));
                float wy = y + 0.22f * cell * (float) Math.sin(Math.PI * 2 * (3 * x / (double) size + 0.61));
                int column = (int) Math.floor(wx / cell), row = (int) Math.floor(wy / cell);
                float first = Float.POSITIVE_INFINITY, second = Float.POSITIVE_INFINITY;
                for (int dy = -1; dy <= 1; dy++) {
                    for (int dx = -1; dx <= 1; dx++) {
                        int c = Math.floorMod(column + dx, cells), r = Math.floorMod(row + dy, cells);
                        float px = pointX[r * cells + c] + (column + dx - c) * cell;
                        float py = pointY[r * cells + c] + (row + dy - r) * cell;
                        float distance = (float) Math.hypot(wx - px, wy - py);
                        if (distance < first) {
                            second = first;
                            first = distance;
                        } else if (distance < second) {
                            second = distance;
                        }
                    }
                }
                float border = (second - first) / cell;
                float line = 1 - Math.clamp(border / 0.2f, 0, 1);
                result[y * size + x] = line * line * (3 - 2 * line);
            }
        }
        return result;
    }

    static byte unorm8(float value) {
        return (byte) Math.round(Math.clamp(value, 0, 1) * 255);
    }
}
