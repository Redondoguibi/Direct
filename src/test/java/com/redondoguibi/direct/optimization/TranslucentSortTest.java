package com.redondoguibi.direct.optimization;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import org.junit.jupiter.api.Test;

class TranslucentSortTest {
    /** One quad: four corners in vanilla order (front face counter-clockwise, triangles 0 1 2 and 2 3 0). */
    private record Quad(double[][] corners) {}

    /** A rectangle on the plane {@code axis = level}, facing {@code +axis} when {@code up}, else {@code -axis}. */
    private static Quad rect(int axis, double level, double a0, double a1, double b0, double b1, boolean up) {
        double[][] c = new double[4][];
        double[][] uv = up ? new double[][] {{a0, b0}, {a1, b0}, {a1, b1}, {a0, b1}} : new double[][] {{a0, b0}, {a0, b1}, {a1, b1}, {a1, b0}};
        for (int i = 0; i < 4; i++) c[i] = point(axis, level, uv[i][0], uv[i][1]);
        // Orient the winding so that the geometric normal points along +axis (up) or -axis.
        double[] n = cross(sub(c[1], c[0]), sub(c[2], c[0]));
        if ((n[axis] > 0) != up) {
            double[] t = c[1];
            c[1] = c[3];
            c[3] = t;
        }
        return new Quad(c);
    }

    private static double[] point(int axis, double level, double a, double b) {
        double[] p = new double[3];
        p[axis] = level;
        p[(axis + 1) % 3] = a;
        p[(axis + 2) % 3] = b;
        return p;
    }

    private static ByteBuffer vertices(List<Quad> quads, int stride, int positionOffset) {
        ByteBuffer buffer = ByteBuffer.allocateDirect(quads.size() * 4 * stride).order(ByteOrder.nativeOrder());
        int v = 0;
        for (Quad quad : quads) {
            for (double[] c : quad.corners()) {
                int at = v++ * stride + positionOffset;
                buffer.putFloat(at, (float) c[0]);
                buffer.putFloat(at + 4, (float) c[1]);
                buffer.putFloat(at + 8, (float) c[2]);
            }
        }
        return buffer;
    }

    private static TranslucentSort.Analysis analyze(List<Quad> quads) {
        return TranslucentSort.analyze(vertices(quads, 32, 0), quads.size() * 4, 32, 0);
    }

    @Test
    void singleQuadAndFlatSurfaceNeedNoSort() {
        assertEquals(TranslucentSort.Kind.NONE, analyze(List.of(rect(1, 0.8879, 0, 1, 0, 1, true))).kind());
        // A sea surface: every block's top face and the backward face vanilla adds for looking up from below.
        List<Quad> sea = new ArrayList<>();
        for (int x = 0; x < 16; x++)
            for (int z = 0; z < 16; z++) {
                sea.add(rect(1, 6.8879, x, x + 1, z, z + 1, true));
                sea.add(rect(1, 6.8879, x, x + 1, z, z + 1, false));
            }
        assertEquals(TranslucentSort.Kind.NONE, analyze(sea).kind());
    }

    @Test
    void offsetsAboveTheEpsilonAreDistinctPlanes() {
        // Vanilla and mods offset overlays by 0.001 block: those are two planes, not one.
        TranslucentSort.Analysis two = analyze(List.of(rect(1, 5, 0, 1, 0, 1, true), rect(1, 5.001, 0, 1, 0, 1, true)));
        assertEquals(TranslucentSort.Kind.STATIC, two.kind());
        assertArrayEquals(new int[] {0, 1}, two.order());
    }

    @Test
    void parallelLayersGetAFixedOrder() {
        // Ice over water: ice top (up), ice bottom (down), water surface (up) and its backward face (down).
        List<Quad> quads = List.of(rect(1, 8, 0, 1, 0, 1, true), rect(1, 7, 0, 1, 0, 1, false),
                rect(1, 6.8879, 0, 1, 0, 1, true), rect(1, 6.8879, 0, 1, 0, 1, false));
        TranslucentSort.Analysis analysis = analyze(quads);
        assertEquals(TranslucentSort.Kind.STATIC, analysis.kind());
        // Up faces from low to high, then down faces from high to low.
        assertArrayEquals(new int[] {2, 0, 1, 3}, analysis.order());
    }

    @Test
    void differentNormalsStayWithVanilla() {
        // A glass block: six faces on three axes.
        List<Quad> glass = new ArrayList<>();
        for (int axis = 0; axis < 3; axis++) {
            glass.add(rect(axis, 0, 0, 1, 0, 1, false));
            glass.add(rect(axis, 1, 0, 1, 0, 1, true));
        }
        assertEquals(TranslucentSort.Kind.DYNAMIC, analyze(glass).kind());
        // Flowing water: a sloped surface next to a flat one.
        Quad sloped = new Quad(new double[][] {{0, 0.5, 0}, {0, 0.9, 1}, {1, 0.9, 1}, {1, 0.5, 0}});
        assertEquals(TranslucentSort.Kind.DYNAMIC, analyze(List.of(rect(1, 0.9, 1, 2, 0, 1, true), sloped)).kind());
    }

    @Test
    void nonPlanarAndFoldedQuadsStayWithVanilla() {
        Quad twisted = new Quad(new double[][] {{0, 0, 0}, {1, 0, 0}, {1, 0.2, 1}, {0, 0, 1}});
        assertEquals(TranslucentSort.Kind.DYNAMIC, analyze(List.of(rect(1, 0, 2, 3, 0, 1, true), twisted)).kind());
        // Triangles 0 1 2 and 2 3 0 facing opposite ways.
        Quad folded = new Quad(new double[][] {{0, 0, 0}, {1, 0, 0}, {1, 0, 1}, {2, 0, 0}});
        assertEquals(TranslucentSort.Kind.DYNAMIC, analyze(List.of(folded)).kind());
    }

    @Test
    void zeroAreaQuadsDoNotMatter() {
        Quad line = new Quad(new double[][] {{0, 3, 0}, {1, 3, 0}, {1, 3, 0}, {0, 3, 0}});
        assertEquals(TranslucentSort.Kind.NONE, analyze(List.of(rect(1, 5, 0, 1, 0, 1, true), line)).kind());
        assertEquals(TranslucentSort.Kind.DYNAMIC, analyze(List.of(line)).kind());
        TranslucentSort.Analysis layers = analyze(List.of(rect(1, 5, 0, 1, 0, 1, true), line, rect(1, 4, 0, 1, 0, 1, true)));
        assertEquals(TranslucentSort.Kind.STATIC, layers.kind());
        assertArrayEquals(new int[] {1, 2, 0}, layers.order());
    }

    @Test
    void readsPositionsAtTheirOffsetAndChecksBounds() {
        List<Quad> quads = List.of(rect(1, 5, 0, 1, 0, 1, true), rect(1, 4, 0, 1, 0, 1, true));
        TranslucentSort.Analysis analysis = TranslucentSort.analyze(vertices(quads, 40, 12), 8, 40, 12);
        assertEquals(TranslucentSort.Kind.STATIC, analysis.kind());
        assertArrayEquals(new int[] {1, 0}, analysis.order());
        ByteBuffer buffer = vertices(quads, 32, 0);
        assertEquals(TranslucentSort.Kind.DYNAMIC, TranslucentSort.analyze(buffer, 12, 32, 0).kind(), "past the buffer");
        assertEquals(TranslucentSort.Kind.DYNAMIC, TranslucentSort.analyze(buffer, 6, 32, 0).kind(), "not whole quads");
        assertEquals(TranslucentSort.Kind.DYNAMIC, TranslucentSort.analyze(buffer, 8, 32, 24).kind(), "position past the vertex");
    }

    /**
     * The fixed order against ray casting: random sections of faces on parallel planes (axis-aligned and tilted),
     * random cameras and view rays. Along every ray, the front faces it hits must be drawn farthest first.
     */
    @Test
    void fixedOrderIsBackToFrontFromEveryCamera() {
        Random random = new Random(1906);
        int checkedPairs = 0;
        for (int scene = 0; scene < 400; scene++) {
            double[] normal = scene % 3 == 0 ? unit(random.nextGaussian(), random.nextGaussian(), random.nextGaussian())
                    : axis(random.nextInt(3));
            double[][] basis = basis(normal);
            List<Quad> quads = new ArrayList<>();
            int count = 2 + random.nextInt(10);
            for (int i = 0; i < count; i++) {
                double level = random.nextInt(8) * 0.75 + random.nextDouble() * 0.01;
                double a0 = random.nextDouble() * 8, b0 = random.nextDouble() * 8;
                quads.add(planar(normal, basis, level, a0, a0 + 1 + random.nextDouble() * 6, b0, b0 + 1 + random.nextDouble() * 6,
                        random.nextBoolean()));
            }
            TranslucentSort.Analysis analysis = analyze(quads);
            if (analysis.kind() == TranslucentSort.Kind.NONE) continue;
            assertEquals(TranslucentSort.Kind.STATIC, analysis.kind(), "scene " + scene);
            int[] position = new int[quads.size()];
            for (int i = 0; i < position.length; i++) position[analysis.order()[i]] = i;
            for (int view = 0; view < 60; view++) {
                double[] camera = {random.nextDouble() * 40 - 12, random.nextDouble() * 40 - 12, random.nextDouble() * 40 - 12};
                for (int ray = 0; ray < 40; ray++) {
                    double[] target = {random.nextDouble() * 16, random.nextDouble() * 16, random.nextDouble() * 16};
                    double[] direction = sub(target, camera);
                    List<double[]> hits = new ArrayList<>(); // {distance, quad}
                    for (int q = 0; q < quads.size(); q++) {
                        double t = hit(quads.get(q), camera, direction);
                        if (t > 0) hits.add(new double[] {t, q});
                    }
                    hits.sort((x, y) -> Double.compare(y[0], x[0]));
                    for (int i = 1; i < hits.size(); i++) {
                        if (hits.get(i - 1)[0] - hits.get(i)[0] < 1e-3) continue; // coplanar overlap: any order
                        assertTrue(position[(int) hits.get(i - 1)[1]] < position[(int) hits.get(i)[1]],
                                "scene " + scene + ": a nearer face is drawn before a farther one");
                        checkedPairs++;
                    }
                }
            }
        }
        assertTrue(checkedPairs > 500, "too few overlapping faces to mean anything: " + checkedPairs);
    }

    private static Quad planar(double[] normal, double[][] basis, double level, double a0, double a1, double b0, double b1, boolean front) {
        double[][] uv = {{a0, b0}, {a1, b0}, {a1, b1}, {a0, b1}};
        double[][] c = new double[4][];
        for (int i = 0; i < 4; i++) {
            c[i] = new double[3];
            for (int k = 0; k < 3; k++) c[i][k] = normal[k] * level + basis[0][k] * uv[i][0] + basis[1][k] * uv[i][1];
        }
        double[] n = cross(sub(c[1], c[0]), sub(c[2], c[0]));
        if ((dot(n, normal) > 0) != front) {
            double[] t = c[1];
            c[1] = c[3];
            c[3] = t;
        }
        return new Quad(c);
    }

    /** Distance along {@code direction} to a front-facing hit (back faces are culled), or -1. */
    private static double hit(Quad quad, double[] origin, double[] direction) {
        double[][] c = quad.corners();
        double best = -1;
        for (int[] tri : new int[][] {{0, 1, 2}, {2, 3, 0}}) {
            double[] a = c[tri[0]], b = c[tri[1]], d = c[tri[2]];
            double[] n = cross(sub(b, a), sub(d, a));
            double facing = dot(n, direction);
            if (facing >= 0) continue; // back face or edge-on
            double t = dot(n, sub(a, origin)) / facing;
            if (t <= 0) continue;
            double[] p = {origin[0] + direction[0] * t, origin[1] + direction[1] * t, origin[2] + direction[2] * t};
            if (dot(cross(sub(b, a), sub(p, a)), n) >= 0 && dot(cross(sub(d, b), sub(p, b)), n) >= 0
                    && dot(cross(sub(a, d), sub(p, d)), n) >= 0) best = t;
        }
        return best;
    }

    private static double[] axis(int axis) {
        double[] v = new double[3];
        v[axis] = 1;
        return v;
    }

    private static double[] unit(double x, double y, double z) {
        double length = Math.sqrt(x * x + y * y + z * z);
        return new double[] {x / length, y / length, z / length};
    }

    private static double[][] basis(double[] normal) {
        double[] helper = Math.abs(normal[0]) < 0.9 ? new double[] {1, 0, 0} : new double[] {0, 1, 0};
        double[] u = cross(normal, helper);
        double length = Math.sqrt(dot(u, u));
        u = new double[] {u[0] / length, u[1] / length, u[2] / length};
        return new double[][] {u, cross(normal, u)};
    }

    private static double[] sub(double[] a, double[] b) {
        return new double[] {a[0] - b[0], a[1] - b[1], a[2] - b[2]};
    }

    private static double[] cross(double[] a, double[] b) {
        return new double[] {a[1] * b[2] - a[2] * b[1], a[2] * b[0] - a[0] * b[2], a[0] * b[1] - a[1] * b[0]};
    }

    private static double dot(double[] a, double[] b) {
        return a[0] * b[0] + a[1] * b[1] + a[2] * b[2];
    }
}
