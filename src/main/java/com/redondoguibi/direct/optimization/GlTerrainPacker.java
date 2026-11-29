package com.redondoguibi.direct.optimization;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

import org.lwjgl.system.MemoryUtil;

/**
 * Converts one vanilla BLOCK-format QUADS layer of a chunk section into Direct's 20-byte GL terrain vertex and groups
 * its quads by exact facing (the technique of Sodium's block-face culling). Runs on the chunk-meshing threads.
 *
 * <p>Vertex layout (20 bytes): position as three unsigned shorts in 1/2048 block steps from -8 (section-local
 * [-8, 24)), block and sky light as one unsigned short (low/high byte), the RGBA8 color unchanged, and UV0 as two
 * floats (unchanged, so atlas sampling stays exact). A layer that does not fit (positions outside the range, light
 * values above 255) is refused and stays on vanilla rendering.
 *
 * <p>Groups, in drawing order: +X, +Z, unaligned, +Y, -Y, -Z, -X. A quad is aligned when both of its triangles
 * (vanilla's 0-1-2 and 2-3-0) have the same single-axis normal in the quantized positions; everything else, including
 * degenerate quads, is unaligned and always drawn. Relative quad order inside a group is preserved.
 */
public final class GlTerrainPacker {
    public static final int STRIDE = 20;
    public static final int FACES = 7;
    public static final int UNALIGNED = 2;
    /** Axis of each group (-1 for unaligned) and its sign. */
    public static final int[] FACE_AXIS = {0, 2, -1, 1, 1, 2, 0};
    public static final int[] FACE_SIGN = {1, 1, 0, 1, -1, -1, -1};
    private static final int[] POSITIVE = {0, 3, 1};
    private static final int[] NEGATIVE = {6, 4, 5};
    static final float SCALE = 2048.0f, BIAS = 8.0f;

    private GlTerrainPacker() {}

    /** A packed layer. Owns {@link #data} (native memory) until {@link #free()}. */
    public static final class Packed {
        public final int layer;
        public final int vertices;
        /** First quad and quad count of each group. */
        public final int[] start = new int[FACES], count = new int[FACES];
        /** Section-local plane coordinate range of each aligned group. */
        public final float[] minPlane = new float[FACES], maxPlane = new float[FACES];
        private ByteBuffer data;

        Packed(int layer, int vertices, ByteBuffer data) {
            this.layer = layer;
            this.vertices = vertices;
            this.data = data;
        }

        public synchronized ByteBuffer data() { return data; }

        public synchronized void free() {
            if (data != null) {
                MemoryUtil.memFree(data);
                data = null;
            }
        }
    }

    /**
     * @param source vertex bytes starting at {@code source.position()}
     * @return the packed layer, or {@code null} when it cannot be represented exactly enough
     */
    public static Packed pack(ByteBuffer source, int vertexCount, int stride, int position, int color, int uv,
            int light, int layer) {
        if (vertexCount <= 0 || vertexCount % 4 != 0 || stride <= 0
                || (long) vertexCount * stride > source.remaining()) return null;
        ByteBuffer in = source.duplicate().order(ByteOrder.nativeOrder());
        int base = in.position();
        int quads = vertexCount / 4;
        byte[] classes = new byte[quads];
        int[] counts = new int[FACES];
        float[] low = new float[FACES], high = new float[FACES];
        java.util.Arrays.fill(low, Float.POSITIVE_INFINITY);
        java.util.Arrays.fill(high, Float.NEGATIVE_INFINITY);
        int[] q = new int[12];
        for (int quad = 0; quad < quads; quad++) {
            for (int v = 0; v < 4; v++) {
                int at = base + (quad * 4 + v) * stride + position;
                for (int k = 0; k < 3; k++) {
                    int packed = quantize(in.getFloat(at + k * 4));
                    if (packed < 0) return null;
                    q[v * 3 + k] = packed;
                }
                int lightAt = base + (quad * 4 + v) * stride + light;
                int block = in.getShort(lightAt), sky = in.getShort(lightAt + 2);
                if (block < 0 || block > 255 || sky < 0 || sky > 255) return null;
            }
            int face = facing(q, 0, 1, 2);
            if (face != UNALIGNED && facing(q, 2, 3, 0) != face) face = UNALIGNED;
            classes[quad] = (byte) face;
            counts[face]++;
            if (face != UNALIGNED) {
                int axis = FACE_AXIS[face];
                float plane = q[axis] / SCALE - BIAS; // all four vertices share it
                low[face] = Math.min(low[face], plane);
                high[face] = Math.max(high[face], plane);
            }
        }
        ByteBuffer out = MemoryUtil.memAlloc(vertexCount * STRIDE);
        Packed result = new Packed(layer, vertexCount, out);
        int[] cursor = new int[FACES];
        int next = 0;
        for (int face = 0; face < FACES; face++) {
            result.start[face] = next;
            result.count[face] = counts[face];
            result.minPlane[face] = counts[face] == 0 || face == UNALIGNED ? 0 : low[face];
            result.maxPlane[face] = counts[face] == 0 || face == UNALIGNED ? 0 : high[face];
            cursor[face] = next;
            next += counts[face];
        }
        for (int quad = 0; quad < quads; quad++) {
            int target = cursor[classes[quad]]++;
            for (int v = 0; v < 4; v++) {
                int src = base + (quad * 4 + v) * stride;
                int dst = (target * 4 + v) * STRIDE;
                out.putShort(dst, (short) quantize(in.getFloat(src + position)));
                out.putShort(dst + 2, (short) quantize(in.getFloat(src + position + 4)));
                out.putShort(dst + 4, (short) quantize(in.getFloat(src + position + 8)));
                out.putShort(dst + 6, (short) (in.getShort(src + light) | in.getShort(src + light + 2) << 8));
                out.putInt(dst + 8, in.getInt(src + color));
                out.putFloat(dst + 12, in.getFloat(src + uv));
                out.putFloat(dst + 16, in.getFloat(src + uv + 4));
            }
        }
        return result;
    }

    /** Section-local position to its 1/2048 step, or -1 outside [-8, 24) (NaN included). */
    static int quantize(float value) {
        float scaled = (value + BIAS) * SCALE;
        if (!(scaled >= 0.0f && scaled <= 65535.0f)) return -1;
        return Math.round(scaled);
    }

    /** Group of triangle (a, b, c) of a quad's quantized positions: exact single-axis normal or unaligned. */
    private static int facing(int[] q, int a, int b, int c) {
        long e1x = q[b * 3] - q[a * 3], e1y = q[b * 3 + 1] - q[a * 3 + 1], e1z = q[b * 3 + 2] - q[a * 3 + 2];
        long e2x = q[c * 3] - q[a * 3], e2y = q[c * 3 + 1] - q[a * 3 + 1], e2z = q[c * 3 + 2] - q[a * 3 + 2];
        long nx = e1y * e2z - e1z * e2y, ny = e1z * e2x - e1x * e2z, nz = e1x * e2y - e1y * e2x;
        int axis = -1, nonZero = 0;
        if (nx != 0) { nonZero++; axis = 0; }
        if (ny != 0) { nonZero++; axis = 1; }
        if (nz != 0) { nonZero++; axis = 2; }
        if (nonZero != 1) return UNALIGNED;
        long n = axis == 0 ? nx : axis == 1 ? ny : nz;
        return n > 0 ? POSITIVE[axis] : NEGATIVE[axis];
    }
}
