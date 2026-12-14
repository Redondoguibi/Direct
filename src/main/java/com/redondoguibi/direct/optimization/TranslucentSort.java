package com.redondoguibi.direct.optimization;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicLong;

import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.blaze3d.vertex.VertexFormatElement;
import com.mojang.blaze3d.vertex.VertexSorting;
import com.redondoguibi.direct.Direct;

/**
 * Sodium's translucency sort types {@code NONE} and {@code STATIC_NORMAL_RELATIVE}, on the vanilla 1.21.1 section
 * meshes: a section whose translucent faces all lie on one plane, or on parallel planes, gets at meshing time an order
 * that is right from every camera position, and is never re-sorted when the camera moves.
 *
 * <p>Vanilla re-sorts the translucent quads of up to 15 visible sections each time the camera moves one block (a worker
 * sort by centroid distance plus an index-buffer upload on the render thread), whatever the section holds. A sea or
 * lake surface is one plane: no order of its quads can change the image. Sections with a few parallel layers (ice over
 * water, glass floors) have an order valid from everywhere. Those sections stop taking the 15 slots, which then go to
 * sections that do need a new order.
 *
 * <p>Why the orders are exact, with back-face culling (the translucent terrain layer culls):
 * <ul>
 * <li>{@code NONE}: every fragment lies on the same plane. Two faces that overlap on screen can only be coplanar
 * overlays, which vanilla's own order already leaves to depth-buffer precision.</li>
 * <li>{@code STATIC}: on parallel planes with unit normal {@code n}, a face whose front is {@code +n} is visible only
 * from {@code n·camera > d}; along any view ray the face with the larger {@code d} is the nearer, so ascending
 * {@code d} is back to front. Faces facing {@code -n} take descending {@code d}. A {@code +n} face and a {@code -n} face
 * that are both visible have the camera between their planes, so no ray reaches both: the two groups never overlap.
 * Vanilla's order by centroid distance can get such overlaps wrong; this one cannot.</li>
 * </ul>
 * A resource pack or shader that moves vertices (waving water) breaks both arguments, so this runs only while the
 * vanilla translucent vertex shader is in use, and not with Raydiance, Iris or Oculus.
 */
public final class TranslucentSort {
    /** Faces closer than this to a common plane count as on it: below the 0.001-block offsets vanilla and mods use. */
    static final double PLANE_EPSILON = 1.0e-4;
    /** Twice the area under which a triangle draws nothing at any distance. */
    static final double MIN_DOUBLE_AREA = 1.0e-7;
    /** A visible triangle must face the plane normal clearly one way: slivers standing on edge are left to vanilla. */
    static final double MIN_FACING = 0.5;
    /** A/B and diagnostics: {@code -Ddirect.translucentSortDebug=true} logs every 20 s. */
    private static final boolean DEBUG = Boolean.getBoolean("direct.translucentSortDebug");

    enum Kind { DYNAMIC, NONE, STATIC }

    /** {@code order} (quad indices, back to front) only for {@link Kind#STATIC}. */
    record Analysis(Kind kind, int[] order) {
        static final Analysis DYNAMIC = new Analysis(Kind.DYNAMIC, null);
        static final Analysis NONE = new Analysis(Kind.NONE, null);
    }

    private TranslucentSort() {}

    /**
     * Pure: classifies the quads ({@code QUADS} mode, vanilla triangulation {@code 0 1 2, 2 3 0}) whose float positions
     * are at {@code positionOffset} in each {@code stride}-byte vertex from {@code source.position()}.
     */
    static Analysis analyze(ByteBuffer source, int vertexCount, int stride, int positionOffset) {
        if (vertexCount < 4 || vertexCount % 4 != 0 || stride <= 0 || positionOffset < 0 || positionOffset + 12 > stride
                || (long) vertexCount * stride > source.remaining()) return Analysis.DYNAMIC;
        ByteBuffer in = source.duplicate().order(ByteOrder.nativeOrder());
        int base = in.position();
        double[] p = new double[vertexCount * 3];
        for (int v = 0; v < vertexCount; v++) {
            int at = base + v * stride + positionOffset;
            p[v * 3] = in.getFloat(at);
            p[v * 3 + 1] = in.getFloat(at + 4);
            p[v * 3 + 2] = in.getFloat(at + 8);
        }
        int quads = vertexCount / 4;
        double[] cross = new double[3];

        // The plane normal comes from the largest triangle: the most precise one.
        double best = 0, nx = 0, ny = 0, nz = 0;
        for (int q = 0; q < quads; q++) {
            for (int t = 0; t < 2; t++) {
                double length = triangle(p, q, t, cross);
                if (length > best) {
                    best = length;
                    nx = cross[0] / length;
                    ny = cross[1] / length;
                    nz = cross[2] / length;
                }
            }
        }
        if (best <= MIN_DOUBLE_AREA) return Analysis.DYNAMIC;

        byte[] facing = new byte[quads];
        double[] offset = new double[quads];
        boolean coplanar = true, first = true;
        double firstOffset = 0;
        for (int q = 0; q < quads; q++) {
            int sign = 0;
            for (int t = 0; t < 2; t++) {
                double length = triangle(p, q, t, cross);
                if (length <= MIN_DOUBLE_AREA) continue; // draws nothing
                double dot = (cross[0] * nx + cross[1] * ny + cross[2] * nz) / length;
                if (Math.abs(dot) < MIN_FACING) return Analysis.DYNAMIC;
                int s = dot > 0 ? 1 : -1;
                if (sign != 0 && s != sign) return Analysis.DYNAMIC; // folded quad
                sign = s;
            }
            if (sign == 0) continue; // invisible: any position in the order
            int v0 = q * 12;
            double d = p[v0] * nx + p[v0 + 1] * ny + p[v0 + 2] * nz;
            for (int k = 1; k < 4; k++) {
                int v = v0 + k * 3;
                if (Math.abs(p[v] * nx + p[v + 1] * ny + p[v + 2] * nz - d) > PLANE_EPSILON) return Analysis.DYNAMIC;
            }
            facing[q] = (byte) sign;
            offset[q] = d;
            if (first) {
                first = false;
                firstOffset = d;
            } else if (Math.abs(d - firstOffset) > PLANE_EPSILON) {
                coplanar = false;
            }
        }
        if (first) return Analysis.DYNAMIC;
        if (coplanar) return Analysis.NONE;

        // Invisible quads first, then +n faces by ascending offset, then -n faces by descending offset (stable sorts).
        Integer[] sorted = new Integer[quads];
        for (int q = 0; q < quads; q++) sorted[q] = q;
        Arrays.sort(sorted, (a, b) -> {
            int group = Integer.compare(group(facing[a]), group(facing[b]));
            if (group != 0) return group;
            if (facing[a] > 0) return Double.compare(offset[a], offset[b]);
            if (facing[a] < 0) return Double.compare(offset[b], offset[a]);
            return 0;
        });
        int[] order = new int[quads];
        for (int i = 0; i < quads; i++) order[i] = sorted[i];
        return new Analysis(Kind.STATIC, order);
    }

    private static int group(byte facing) {
        return facing == 0 ? 0 : facing > 0 ? 1 : 2;
    }

    /** Cross product of triangle {@code t} of quad {@code q} into {@code out}; returns its length (twice the area). */
    private static double triangle(double[] p, int q, int t, double[] out) {
        int a = q * 12 + (t == 0 ? 0 : 6), b = q * 12 + (t == 0 ? 3 : 9), c = q * 12 + (t == 0 ? 6 : 0);
        double ux = p[b] - p[a], uy = p[b + 1] - p[a + 1], uz = p[b + 2] - p[a + 2];
        double vx = p[c] - p[a], vy = p[c + 1] - p[a + 1], vz = p[c + 2] - p[a + 2];
        out[0] = uy * vz - uz * vy;
        out[1] = uz * vx - ux * vz;
        out[2] = ux * vy - uy * vx;
        return Math.sqrt(out[0] * out[0] + out[1] * out[1] + out[2] * out[2]);
    }

    // ---- Runtime ----

    /** Set on the render thread whenever every section is rebuilt; read by the meshing threads. */
    private static volatile boolean active;
    private static final AtomicLong none = new AtomicLong(), fixed = new AtomicLong(), dynamic = new AtomicLong();
    private static long skipped, lastReport = System.nanoTime();
    private static String lastReason;

    private static boolean featureEnabled() {
        var settings = OptimizationMixinPlugin.settings();
        return settings != null && settings.enabled(OptimizationSettings.Feature.TRANSLUCENT_SORT);
    }

    /**
     * HEAD of LevelRenderer.allChanged (level load, resource reload, video settings): every section is about to be
     * rebuilt, so the shader check made here covers all the meshes that follow.
     */
    public static void refresh() {
        String reason = featureEnabled() ? FogOcclusion.vanillaFiles(new String[] {
                "shaders/core/rendertype_translucent.json", "shaders/core/rendertype_translucent.vsh"}) : "disabled";
        active = reason == null;
        if (reason != null && !"disabled".equals(reason) && !reason.equals(lastReason))
            Direct.LOGGER.info("Direct static translucent sort stays off: {}", reason);
        lastReason = reason;
    }

    /**
     * Meshing thread, in place of {@code MeshData.sortQuads} for a section's translucent layer. Returns the sort state
     * vanilla keeps for later re-sorts, or {@code null} when the order built here holds from every camera position.
     */
    public static MeshData.SortState sort(MeshData mesh, ByteBufferBuilder buffer, VertexSorting sorting, Sorter original) {
        if (!active) return original.sort(mesh, buffer, sorting);
        MeshData.DrawState state = mesh.drawState();
        VertexFormat format = state.format();
        if (format != DefaultVertexFormat.BLOCK || state.mode() != VertexFormat.Mode.QUADS) return original.sort(mesh, buffer, sorting);
        Analysis analysis = analyze(mesh.vertexBuffer(), state.vertexCount(), format.getVertexSize(),
                format.getOffset(VertexFormatElement.POSITION));
        switch (analysis.kind()) {
            case NONE -> {
                MeshData.SortState sorted = original.sort(mesh, buffer, sorting);
                if (sorted == null) return null;
                none.incrementAndGet();
                return null;
            }
            case STATIC -> {
                int[] order = analysis.order();
                MeshData.SortState sorted = original.sort(mesh, buffer, centroids -> order.length == centroids.length
                        ? order.clone() : sorting.sort(centroids));
                if (sorted == null) return null;
                fixed.incrementAndGet();
                return null;
            }
            default -> {
                dynamic.incrementAndGet();
                return original.sort(mesh, buffer, sorting);
            }
        }
    }

    /** The wrapped vanilla call. */
    @FunctionalInterface
    public interface Sorter {
        MeshData.SortState sort(MeshData mesh, ByteBufferBuilder buffer, VertexSorting sorting);
    }

    /** Render thread, HEAD of RenderSection.resortTransparency: true when the section's order never needs redoing. */
    public static boolean skipResort(MeshData.SortState state, boolean hasTranslucent) {
        report();
        if (state != null || !hasTranslucent) return false;
        skipped++;
        return true;
    }

    private static void report() {
        if (!DEBUG || System.nanoTime() - lastReport < 20_000_000_000L) return;
        lastReport = System.nanoTime();
        Direct.LOGGER.info("Direct static translucent sort: meshes none={} static={} dynamic={}, {} re-sorts skipped in 20 s",
                none.getAndSet(0), fixed.getAndSet(0), dynamic.getAndSet(0), skipped);
        skipped = 0;
    }
}
