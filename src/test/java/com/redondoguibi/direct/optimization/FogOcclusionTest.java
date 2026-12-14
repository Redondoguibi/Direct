package com.redondoguibi.direct.optimization;

import static org.junit.jupiter.api.Assertions.*;

import java.util.Random;

import org.junit.jupiter.api.Test;

/** Sodium's fog occlusion: a culled section must be fully fogged at every point its geometry can reach. */
class FogOcclusionTest {
    /** The vanilla shader's fog distance (fog.glsl): length for a sphere, max(length(xz), |y|) for a cylinder. */
    private static double fogDistance(double x, double y, double z, boolean sphere) {
        return sphere ? Math.sqrt(x * x + y * y + z * z) : Math.max(Math.sqrt(x * x + z * z), Math.abs(y));
    }

    @Test
    void culledSectionsAreFullyFoggedEverywhere() {
        Random random = new Random(1234);
        int culled = 0;
        for (int i = 0; i < 20_000; i++) {
            boolean sphere = random.nextBoolean();
            double distance = 16 + random.nextDouble() * 240;
            double rx = (random.nextInt(41) - 20) * 16 - random.nextDouble() * 16;
            double ry = (random.nextInt(25) - 12) * 16 - random.nextDouble() * 16;
            double rz = (random.nextInt(41) - 20) * 16 - random.nextDouble() * 16;
            if (!FogOcclusion.beyond(rx, ry, rz, distance, sphere)) continue;
            culled++;
            double m = FogOcclusion.MODEL_MARGIN;
            // Every corner and a dense set of points of the expanded box, plus random interior points.
            for (int s = 0; s <= 8; s++) for (int t = 0; t <= 8; t++) for (int u = 0; u <= 8; u++) {
                double x = rx - m + (16 + 2 * m) * s / 8, y = ry - m + (16 + 2 * m) * t / 8, z = rz - m + (16 + 2 * m) * u / 8;
                assertTrue(fogDistance(x, y, z, sphere) >= distance, "point inside the fog at " + x + "," + y + "," + z);
            }
            for (int k = 0; k < 32; k++) {
                double x = rx - m + random.nextDouble() * (16 + 2 * m), y = ry - m + random.nextDouble() * (16 + 2 * m),
                        z = rz - m + random.nextDouble() * (16 + 2 * m);
                assertTrue(fogDistance(x, y, z, sphere) >= distance);
            }
        }
        assertTrue(culled > 1000, "the sample must exercise culling: " + culled);
    }

    @Test
    void sectionsTouchingTheFogAreKept() {
        // Camera at the origin; a section whose near face (minus the model margin) is just inside the fog end stays.
        assertFalse(FogOcclusion.beyond(190, -8, -8, 192, false));
        assertTrue(FogOcclusion.beyond(194, -8, -8, 192, false));
        // The section that holds the camera is never culled.
        assertFalse(FogOcclusion.beyond(-8, -8, -8, 1, true));
        // Cylinder: far below only counts through |y|; the sphere culls the same section by its full distance.
        assertFalse(FogOcclusion.beyond(100, -80, -8, 140, false));
        assertTrue(FogOcclusion.beyond(100, -100, 100, 140, true));
    }

    @Test
    void onlyOpaqueFogWithAnEndCulls() {
        assertEquals(192.5, FogOcclusion.cullDistance(172.8f, 192f, 1f), 1e-6);
        assertTrue(Double.isNaN(FogOcclusion.cullDistance(172.8f, 192f, 0.99f)), "translucent fog");
        assertTrue(Double.isNaN(FogOcclusion.cullDistance(Float.MAX_VALUE, 192f, 1f)), "setupNoFog");
        assertTrue(Double.isNaN(FogOcclusion.cullDistance(10f, Float.POSITIVE_INFINITY, 1f)), "no end");
        assertTrue(Double.isNaN(FogOcclusion.cullDistance(-8f, 0f, 1f)), "degenerate end");
    }
}
