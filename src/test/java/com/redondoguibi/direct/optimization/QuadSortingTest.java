package com.redondoguibi.direct.optimization;

import static org.junit.jupiter.api.Assertions.*;

import java.util.Random;

import org.joml.Vector3f;
import org.junit.jupiter.api.Test;

import com.google.common.primitives.Floats;
import com.mojang.blaze3d.vertex.VertexSorting;

import it.unimi.dsi.fastutil.ints.IntArrays;

/**
 * The radix order must be vanilla's exactly: the same comparator merge sort is run as the reference (mixins are not
 * applied in unit tests, so {@code VertexSorting.byDistance} here is vanilla's own).
 */
class QuadSortingTest {
    private static int[] vanilla(float[] distances) {
        int[] order = new int[distances.length];
        for (int i = 0; i < order.length; i++) order[i] = i;
        IntArrays.mergeSort(order, (a, b) -> Floats.compare(distances[b], distances[a]));
        return order;
    }

    @Test
    void sameOrderAsVanillaOnRandomInput() {
        Random random = new Random(1234);
        float[] specials = {0.0f, -0.0f, Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY, Float.MIN_VALUE,
                -Float.MIN_VALUE, Float.MAX_VALUE, -Float.MAX_VALUE, 1.0f, -1.0f, Float.intBitsToFloat(0x7fc00001)};
        for (int round = 0; round < 3000; round++) {
            int n = round < 200 ? round : random.nextInt(4000);
            float[] d = new float[n];
            int mode = round % 5;
            for (int i = 0; i < n; i++) {
                d[i] = switch (mode) {
                    case 0 -> random.nextFloat() * 4096f;                        // distances squared
                    case 1 -> random.nextInt(8);                                 // many ties
                    case 2 -> specials[random.nextInt(specials.length)];          // signs, zeros, NaN, infinities
                    case 3 -> (random.nextFloat() - 0.5f) * 100f;                // ORTHOGRAPHIC_Z: negative values
                    default -> Float.intBitsToFloat(random.nextInt());           // any bit pattern
                };
            }
            assertArrayEquals(vanilla(d), QuadSorting.descending(d), "round " + round + " mode " + mode + " n " + n);
        }
    }

    @Test
    void sameOrderAsVanillaVertexSorting() {
        Random random = new Random(99);
        for (int round = 0; round < 300; round++) {
            int n = random.nextInt(3000);
            Vector3f[] centroids = new Vector3f[n];
            for (int i = 0; i < n; i++) {
                // Quantized positions (block model coordinates) make equal distances common.
                centroids[i] = new Vector3f(random.nextInt(64) * 0.5f, random.nextInt(32) * 0.5f, random.nextInt(64) * 0.5f);
            }
            Vector3f camera = new Vector3f(random.nextFloat() * 32, random.nextFloat() * 16, random.nextFloat() * 32);
            int[] expected = VertexSorting.byDistance(camera).sort(centroids);
            assertArrayEquals(expected, new RadixVertexSorting(camera::distanceSquared).sort(centroids));
            assertArrayEquals(VertexSorting.ORTHOGRAPHIC_Z.sort(centroids),
                    new RadixVertexSorting(vector -> -vector.z()).sort(centroids));
        }
    }

    @Test
    void keysFollowFloatCompare() {
        float[] values = {Float.NEGATIVE_INFINITY, -5f, -0.0f, 0.0f, Float.MIN_VALUE, 3f, Float.POSITIVE_INFINITY, Float.NaN};
        for (float a : values) {
            for (float b : values) {
                int expected = -Integer.signum(Float.compare(a, b)); // descending
                int actual = Integer.signum(Integer.compareUnsigned(QuadSorting.descendingKey(a), QuadSorting.descendingKey(b)));
                assertEquals(expected, actual, a + " vs " + b);
            }
        }
    }
}
