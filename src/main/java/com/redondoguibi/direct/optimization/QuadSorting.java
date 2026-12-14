package com.redondoguibi.direct.optimization;

/**
 * The order of vanilla's {@code VertexSorting.byDistance}, computed in linear time: quads by descending distance, equal
 * distances in index order. Vanilla sorts the indices with {@code IntArrays.mergeSort} (stable) and the comparator
 * {@code Floats.compare(d[b], d[a])}; a stable least-significant-digit radix sort over the same total order
 * ({@link Float#compare}: {@code -0.0 < 0.0}, every NaN equal and above everything) returns the identical permutation.
 *
 * <p>Used for every translucent sort that goes through {@code VertexSorting}: batched or vanilla entity buffers
 * ({@code MeshData.sortQuads}) and the translucent layer of chunk sections when they are built or re-sorted. Pure and
 * thread-safe (the section re-sorts run on worker threads).
 */
public final class QuadSorting {
    /** Below this many quads an insertion sort is cheaper than four counting passes. */
    static final int RADIX_MIN = 48;

    private QuadSorting() {}

    /** Indices {@code 0..n-1} ordered by descending {@code distances}, ties in index order. */
    public static int[] descending(float[] distances) {
        int n = distances.length;
        int[] order = new int[n];
        for (int i = 0; i < n; i++) order[i] = i;
        if (n < RADIX_MIN) {
            insertion(distances, order);
            return order;
        }
        int[] keys = new int[n];
        for (int i = 0; i < n; i++) keys[i] = descendingKey(distances[i]);
        int[] otherKeys = new int[n], otherOrder = new int[n];
        int[] count = new int[256];
        for (int shift = 0; shift < 32; shift += 8) {
            java.util.Arrays.fill(count, 0);
            for (int i = 0; i < n; i++) count[(keys[i] >>> shift) & 0xFF]++;
            if (count[(keys[0] >>> shift) & 0xFF] == n) continue; // every key has the same digit: nothing moves
            for (int b = 0, sum = 0; b < 256; b++) {
                int c = count[b];
                count[b] = sum;
                sum += c;
            }
            for (int i = 0; i < n; i++) {
                int key = keys[i];
                int slot = count[(key >>> shift) & 0xFF]++;
                otherKeys[slot] = key;
                otherOrder[slot] = order[i];
            }
            int[] swap = keys;
            keys = otherKeys;
            otherKeys = swap;
            swap = order;
            order = otherOrder;
            otherOrder = swap;
        }
        return order;
    }

    /**
     * A key whose unsigned ascending order is {@code value}'s descending {@link Float#compare} order. {@code
     * floatToIntBits} folds every NaN into one value, as {@code Float.compare} treats them as equal.
     */
    static int descendingKey(float value) {
        int bits = Float.floatToIntBits(value);
        int signed = bits ^ ((bits >> 31) & 0x7fffffff); // signed int order == Float.compare order
        return ~signed ^ 0x80000000;                      // reversed, then shifted to unsigned order
    }

    /** Stable descending insertion sort of {@code order} by {@code distances} (the order of small inputs). */
    private static void insertion(float[] distances, int[] order) {
        for (int i = 1; i < order.length; i++) {
            int index = order[i];
            float value = distances[index];
            int j = i - 1;
            while (j >= 0 && Float.compare(distances[order[j]], value) < 0) {
                order[j + 1] = order[j];
                j--;
            }
            order[j + 1] = index;
        }
    }
}
