package com.redondoguibi.direct.optimization;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import org.joml.Matrix4f;
import org.junit.jupiter.api.Test;

class GlTerrainLogicTest {
    private static final int STRIDE = 32;

    private static ByteBuffer quads(float[]... positions) {
        ByteBuffer out = ByteBuffer.allocateDirect(positions.length * 4 * STRIDE).order(ByteOrder.nativeOrder());
        int n = 0;
        for (float[] p : positions) {
            for (int v = 0; v < 4; v++) {
                int at = (n * 4 + v) * STRIDE;
                out.putFloat(at, p[v * 3]).putFloat(at + 4, p[v * 3 + 1]).putFloat(at + 8, p[v * 3 + 2]);
                out.putInt(at + 12, 0xFF000000 | n);
                out.putFloat(at + 16, n / 64f).putFloat(at + 20, v / 4f);
                out.putShort(at + 24, (short) (v * 16)).putShort(at + 26, (short) 240);
            }
            n++;
        }
        return out;
    }

    private static float[] up(float y) { return new float[] {0, y, 1, 1, y, 1, 1, y, 0, 0, y, 0}; }
    private static float[] down(float y) { return new float[] {0, y, 0, 1, y, 0, 1, y, 1, 0, y, 1}; }
    private static float[] east(float x) { return new float[] {x, 0, 1, x, 0, 0, x, 1, 0, x, 1, 1}; }
    private static float[] cross() { return new float[] {0, 0, 0, 1, 0, 1, 1, 1, 1, 0, 1, 0}; }

    private static GlTerrainPacker.Packed pack(ByteBuffer quads) {
        return GlTerrainPacker.pack(quads, quads.capacity() / STRIDE, STRIDE, 0, 12, 16, 24, 0);
    }

    @Test
    void groupsQuadsByExactFacingAndKeepsTheirOrder() {
        // Interleaved: up(3), cross, east(2), up(5), down(1), east(7)
        GlTerrainPacker.Packed packed = pack(quads(up(3), cross(), east(2), up(5), down(1), east(7)));
        assertNotNull(packed);
        try {
            // Order: +X, +Z, unaligned, +Y, -Y, -Z, -X
            assertArrayEquals(new int[] {2, 0, 1, 2, 1, 0, 0}, packed.count);
            assertArrayEquals(new int[] {0, 2, 2, 3, 5, 6, 6}, packed.start);
            assertEquals(2f, packed.minPlane[0]);
            assertEquals(7f, packed.maxPlane[0]);
            assertEquals(3f, packed.minPlane[3]);
            assertEquals(5f, packed.maxPlane[3]);
            assertEquals(1f, packed.minPlane[4]);
            // Quads within a group keep their relative order (color carries the source index).
            ByteBuffer data = packed.data();
            int[] sourceOrder = new int[6];
            for (int q = 0; q < 6; q++) sourceOrder[q] = data.getInt(q * 4 * GlTerrainPacker.STRIDE + 8) & 0xFFFFFF;
            assertArrayEquals(new int[] {2, 5, 1, 0, 3, 4}, sourceOrder);
            // Positions decode exactly; light, colour and UV are carried unchanged.
            int first = 0; // east(2), vertex 0 = (2, 0, 1)
            assertEquals(2f, data.getShort(first) / 2048f - 8f);
            assertEquals(1f, (data.getShort(first + 4) & 0xFFFF) / 2048f - 8f);
            assertEquals(0 | 240 << 8, data.getShort(first + 6) & 0xFFFF);
            assertEquals(2 / 64f, data.getFloat(first + 12));
        } finally {
            packed.free();
        }
    }

    @Test
    void refusesWhatItCannotRepresent() {
        assertNull(pack(quads(new float[] {0, 30, 0, 1, 30, 0, 1, 30, 1, 0, 30, 1})), "beyond 24 blocks");
        assertNull(pack(quads(new float[] {-9, 0, 0, 1, 0, 0, 1, 0, 1, 0, 0, 1})), "below -8 blocks");
        assertNull(pack(quads(new float[] {Float.NaN, 0, 0, 1, 0, 0, 1, 0, 1, 0, 0, 1})), "NaN");
        ByteBuffer bright = quads(up(1));
        bright.putShort(24, (short) 300);
        assertNull(pack(bright), "light above 255");
        assertNull(GlTerrainPacker.pack(quads(up(1)), 3, STRIDE, 0, 12, 16, 24, 0), "not quads");
        // The ends of the range are accepted: -8 and the last 16-bit step below 24.
        float top = 65535 / 2048f - 8;
        GlTerrainPacker.Packed edge = pack(quads(new float[] {-8, -8, -8, top, -8, -8, top, top, -8, -8, top, -8}));
        assertNotNull(edge);
        assertEquals(65535, edge.data().getShort(GlTerrainPacker.STRIDE) & 0xFFFF);
        edge.free();
        assertNull(pack(quads(new float[] {0, 0, 0, 24, 0, 0, 24, 0, 1, 0, 0, 1})), "24 itself is outside");
    }

    @Test
    void arenaAllocatesFirstFitCoalescesAndGrows() {
        GlTerrainArena arena = new GlTerrainArena(100);
        int a = arena.allocate(30), b = arena.allocate(30), c = arena.allocate(30);
        assertEquals(List.of(0, 30, 60), List.of(a, b, c));
        assertEquals(-1, arena.allocate(20));
        arena.release(b, 30);
        assertEquals(30, arena.allocate(20));
        arena.release(30, 20);
        arena.release(a, 30);
        arena.release(c, 30);
        assertEquals(1, arena.freeRanges(), "everything coalesced");
        assertEquals(0, arena.used());
        assertEquals(0, arena.allocate(100));
        assertThrows(IllegalStateException.class, () -> { arena.release(0, 100); arena.release(0, 100); });
        GlTerrainArena growing = new GlTerrainArena(10);
        growing.allocate(10);
        growing.grow(25);
        assertEquals(10, growing.allocate(15));
        GlTerrainArena tail = new GlTerrainArena(10);
        tail.allocate(4);
        tail.grow(20);
        assertEquals(1, tail.freeRanges(), "the free tail is extended, not duplicated");
        assertEquals(4, tail.allocate(16));
        // Random churn keeps the bookkeeping exact.
        Random random = new Random(7);
        GlTerrainArena churn = new GlTerrainArena(10_000);
        List<int[]> live = new ArrayList<>();
        for (int i = 0; i < 20_000; i++) {
            if (live.isEmpty() || random.nextInt(3) > 0) {
                int size = 1 + random.nextInt(200), at = churn.allocate(size);
                if (at >= 0) {
                    for (int[] other : live) assertTrue(at + size <= other[0] || other[0] + other[1] <= at, "overlap");
                    live.add(new int[] {at, size});
                }
            } else {
                int[] range = live.remove(random.nextInt(live.size()));
                churn.release(range[0], range[1]);
            }
        }
        long used = live.stream().mapToLong(r -> r[1]).sum();
        assertEquals(used, churn.used());
    }

    @Test
    void arenaTakesTheSmallestFittingRangeAndRejectsOverlappingReleases() {
        GlTerrainArena arena = new GlTerrainArena(100);
        int a = arena.allocate(10), b = arena.allocate(40), c = arena.allocate(10), d = arena.allocate(20);
        assertEquals(List.of(0, 10, 50, 60), List.of(a, b, c, d));
        arena.release(b, 40); // free: [10,40) of 40 and [80,100) of 20
        assertEquals(40, arena.largestFreeRange());
        assertEquals(80, arena.allocate(15), "the 20-vertex tail fits better than the 40-vertex hole");
        assertEquals(10, arena.allocate(40), "the hole is still whole");
        assertEquals(5, arena.largestFreeRange());
        // A release that would overlap a free range is refused before the bookkeeping changes.
        arena.release(c, 10); // free: [50,60) and [95,100)
        long before = arena.used();
        assertThrows(IllegalStateException.class, () -> arena.release(45, 10));
        assertThrows(IllegalStateException.class, () -> arena.release(50, 5));
        assertEquals(before, arena.used());
        assertEquals(2, arena.freeRanges());
    }

    @Test
    void arenaMatchesABruteForceBestFit() {
        // Reference: a bitmap of used vertices, scanned for the smallest maximal free run (lowest start on ties).
        Random random = new Random(11);
        int capacity = 4_000;
        GlTerrainArena arena = new GlTerrainArena(capacity);
        boolean[] usedVertex = new boolean[capacity];
        List<int[]> live = new ArrayList<>();
        for (int i = 0; i < 20_000; i++) {
            if (live.isEmpty() || random.nextInt(5) > 1) {
                int size = 1 + random.nextInt(120), expected = -1, bestLength = Integer.MAX_VALUE;
                for (int start = 0; start < capacity; ) {
                    if (usedVertex[start]) { start++; continue; }
                    int end = start;
                    while (end < capacity && !usedVertex[end]) end++;
                    if (end - start >= size && end - start < bestLength) { bestLength = end - start; expected = start; }
                    start = end;
                }
                int at = arena.allocate(size);
                assertEquals(expected, at, "step " + i);
                if (at >= 0) {
                    for (int v = at; v < at + size; v++) usedVertex[v] = true;
                    live.add(new int[] {at, size});
                }
            } else {
                int[] range = live.remove(random.nextInt(live.size()));
                for (int v = range[0]; v < range[0] + range[1]; v++) usedVertex[v] = false;
                arena.release(range[0], range[1]);
            }
        }
        long used = live.stream().mapToLong(r -> r[1]).sum();
        assertEquals(used, arena.used());
    }

    @Test
    void cullingKeepsEveryGroupThatCanBeFrontFacing() {
        // Brute force: a group is needed when some quad plane in its range faces the eye (perspective camera at the
        // origin, so the facing of a plane at coordinate T along +axis is simply T < 0, along -axis T > 0).
        GlTerrainPacker.Packed packed = pack(quads(up(3), down(1), east(2), east(7),
                new float[] {0, 0, 4, 1, 0, 4, 1, 1, 4, 0, 1, 4}, // +Z at z = 4
                new float[] {1, 0, 6, 0, 0, 6, 0, 1, 6, 1, 1, 6}, // -Z at z = 6
                new float[] {5, 1, 0, 5, 1, 1, 5, 0, 1, 5, 0, 0}, // -X at x = 5
                cross()));
        GlTerrainMesh mesh = GlTerrainMesh.of(packed, 0, 1);
        packed.free();
        GlTerrainCulling culling = new GlTerrainCulling();
        Random random = new Random(3);
        for (int trial = 0; trial < 2000; trial++) {
            Matrix4f view = new Matrix4f().rotateX(random.nextFloat() * 6.28f).rotateY(random.nextFloat() * 6.28f);
            Matrix4f projection = new Matrix4f().perspective(1.2f, 1.6f, 0.05f, 500);
            float[] m = new float[16];
            new Matrix4f(projection).mul(view).get(m);
            culling.update(m);
            float ox = random.nextFloat() * 40 - 20, oy = random.nextFloat() * 40 - 20, oz = random.nextFloat() * 40 - 20;
            int mask = culling.mask(mesh, ox, oy, oz);
            assertTrue((mask & 1 << GlTerrainPacker.UNALIGNED) != 0);
            for (int face = 0; face < GlTerrainPacker.FACES; face++) {
                int axis = GlTerrainPacker.FACE_AXIS[face];
                if (axis < 0 || mesh.count[face] == 0) continue;
                double base = axis == 0 ? ox : axis == 1 ? oy : oz;
                boolean visible = GlTerrainPacker.FACE_SIGN[face] > 0
                        ? base + mesh.minPlane[face] < 0 : base + mesh.maxPlane[face] > 0;
                if (visible) assertTrue((mask & 1 << face) != 0, "face " + face + " offset " + ox + "," + oy + "," + oz);
                // Away from the slack, a back-facing group is dropped.
                boolean clearlyHidden = GlTerrainPacker.FACE_SIGN[face] > 0
                        ? base + mesh.minPlane[face] > 0.1 : base + mesh.maxPlane[face] < -0.1;
                if (clearlyHidden) assertEquals(0, mask & 1 << face, "face " + face + " should be culled");
            }
        }
    }

    @Test
    void runsSplitAtEveryHiddenGroupByDefault() {
        org.junit.jupiter.api.Assumptions.assumeTrue(GlTerrainCulling.MAX_MERGED_GAP_QUADS == 0);
        int[] start = {0, 10, 20, 1000, 1010, 1020, 1030};
        int[] count = {10, 10, 980, 10, 10, 10, 10};
        GlTerrainMesh mesh = new GlTerrainMesh(0, 0, 1, start, count, new float[7], new float[7]);
        List<String> runs = new ArrayList<>();
        GlTerrainCulling.runs(mesh, 0b1101101, (first, quads) -> runs.add(first + "+" + quads));
        assertEquals(List.of("0+10", "20+990", "1020+20"), runs);
        runs.clear();
        // Empty groups never split a run.
        GlTerrainMesh sparse = new GlTerrainMesh(0, 0, 1, new int[] {0, 5, 5, 5, 9, 9, 9}, new int[] {5, 0, 0, 4, 0, 0, 3},
                new float[7], new float[7]);
        GlTerrainCulling.runs(sparse, 0b1111111, (first, quads) -> runs.add(first + "+" + quads));
        assertEquals(List.of("0+12"), runs);
    }

    @Test
    void runsBridgeSmallGapsOnly() {
        org.junit.jupiter.api.Assumptions.assumeTrue(GlTerrainCulling.MAX_MERGED_GAP_QUADS == 256,
                "bridging cases written for a 256-quad gap (-Ddirect.glTerrainGap=256)");
        int[] start = {0, 10, 20, 1000, 1010, 1020, 1030};
        int[] count = {10, 10, 980, 10, 10, 10, 10};
        GlTerrainMesh mesh = new GlTerrainMesh(0, 0, 1, start, count, new float[7], new float[7]);
        List<String> runs = new ArrayList<>();
        GlTerrainCulling.runs(mesh, 0b1111111, (first, quads) -> runs.add(first + "+" + quads));
        assertEquals(List.of("0+1040"), runs);
        runs.clear();
        // +Z (10 quads) hidden between +X and unaligned: bridged. -Y (10) hidden: bridged. Big unaligned hidden: split.
        GlTerrainCulling.runs(mesh, 0b1101101, (first, quads) -> runs.add(first + "+" + quads));
        assertEquals(List.of("0+1040"), runs);
        runs.clear();
        GlTerrainCulling.runs(mesh, 0b1111011, (first, quads) -> runs.add(first + "+" + quads));
        assertEquals(List.of("0+20", "1000+40"), runs);
        runs.clear();
        GlTerrainCulling.runs(mesh, 0, (first, quads) -> runs.add(first + "+" + quads));
        assertEquals(List.of(), runs);
    }
}
