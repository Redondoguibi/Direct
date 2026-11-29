package com.redondoguibi.direct.optimization;

/**
 * Which face groups of a section can be front-facing, under any projective view-projection matrix (the same test as
 * Direct's DX12 terrain, so view bobbing and unusual projections are covered). By 2D homogeneous rasterization a
 * triangle's facing is the sign of det[(x,y,w)(p0), (x,y,w)(p1), (x,y,w)(p2)] (positive = counter-clockwise = OpenGL's
 * front face). For a triangle of one axis-aligned plane family translated to plane coordinate T that determinant is
 * affine, alpha + beta * T, so over a group's plane range its maximum is at an endpoint.
 */
final class GlTerrainCulling {
    /** Camera-relative slack on each plane range: covers float rounding of the section offset. */
    static final double SLACK = 1.0 / 32.0;
    /**
     * A back-facing group between two drawn ones is drawn too (then rejected by the rasterizer) up to this size. Zero:
     * with direct multi-draws an extra draw is cheaper than shading back faces (UHD 630, opaque terrain GPU time:
     * 1.03 ms bridging up to 256 quads, 0.91 ms bridging none).
     */
    static final int MAX_MERGED_GAP_QUADS = Integer.getInteger("direct.glTerrainGap", 0);
    static final int ALL = (1 << GlTerrainPacker.FACES) - 1;

    final double[] alpha = new double[GlTerrainPacker.FACES], beta = new double[GlTerrainPacker.FACES];

    /** @param m view-projection, column-major (JOML {@code get(float[])}) */
    void update(float[] m) {
        for (int face = 0; face < GlTerrainPacker.FACES; face++) {
            int axis = GlTerrainPacker.FACE_AXIS[face];
            if (axis < 0) { alpha[face] = 1; beta[face] = 0; continue; }
            int u = (axis + 1) % 3, v = (axis + 2) % 3;
            if (GlTerrainPacker.FACE_SIGN[face] < 0) { int t = u; u = v; v = t; }
            double[] at = new double[2];
            for (int sample = 0; sample < 2; sample++) {
                double[] p0 = new double[3], p1 = new double[3], p2 = new double[3];
                p0[axis] = p1[axis] = p2[axis] = sample;
                p1[u] = 1;
                p2[v] = 1;
                at[sample] = determinant(project(m, p0), project(m, p1), project(m, p2));
            }
            alpha[face] = at[0];
            beta[face] = at[1] - at[0];
        }
    }

    /** @param offset the section's camera-relative origin, exactly as the shader adds it */
    int mask(GlTerrainMesh mesh, float offsetX, float offsetY, float offsetZ) {
        int mask = 1 << GlTerrainPacker.UNALIGNED;
        for (int face = 0; face < GlTerrainPacker.FACES; face++) {
            int axis = GlTerrainPacker.FACE_AXIS[face];
            if (axis < 0 || mesh.count[face] == 0) continue;
            double base = axis == 0 ? offsetX : axis == 1 ? offsetY : offsetZ;
            double low = base + mesh.minPlane[face] - SLACK, high = base + mesh.maxPlane[face] + SLACK;
            if (Math.max(alpha[face] + beta[face] * low, alpha[face] + beta[face] * high) > 0.0) mask |= 1 << face;
        }
        return mask;
    }

    interface RunSink { void run(int firstQuad, int quads); }

    /** Contiguous runs of the groups in {@code mask}; small back-facing gaps are bridged. */
    static void runs(GlTerrainMesh mesh, int mask, RunSink sink) {
        int start = 0, end = 0, gap = 0;
        boolean open = false;
        for (int face = 0; face < GlTerrainPacker.FACES; face++) {
            int count = mesh.count[face];
            if (count == 0) continue;
            if ((mask & 1 << face) == 0) {
                if (open) gap += count;
                continue;
            }
            if (open && gap > MAX_MERGED_GAP_QUADS) {
                sink.run(start, end - start);
                open = false;
            }
            if (!open) { start = mesh.start[face]; open = true; }
            end = mesh.start[face] + count;
            gap = 0;
        }
        if (open) sink.run(start, end - start);
    }

    private static double[] project(float[] m, double[] p) {
        int[] rows = {0, 1, 3};
        double[] out = new double[3];
        for (int k = 0; k < 3; k++) {
            int row = rows[k];
            out[k] = m[row] * p[0] + m[4 + row] * p[1] + m[8 + row] * p[2] + m[12 + row];
        }
        return out;
    }

    private static double determinant(double[] a, double[] b, double[] c) {
        return a[0] * (b[1] * c[2] - b[2] * c[1]) + a[1] * (b[2] * c[0] - b[0] * c[2]) + a[2] * (b[0] * c[1] - b[1] * c[0]);
    }
}
