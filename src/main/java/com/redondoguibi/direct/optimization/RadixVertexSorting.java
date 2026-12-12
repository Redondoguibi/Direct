package com.redondoguibi.direct.optimization;

import org.joml.Vector3f;

import com.mojang.blaze3d.vertex.VertexSorting;

/**
 * What {@code VertexSorting.byDistance(DistanceFunction)} returns while {@code direct.radix_quad_sort} is on: the same
 * distances from the same function, ordered by {@link QuadSorting#descending} instead of a comparator merge sort.
 */
public final class RadixVertexSorting implements VertexSorting {
    private final VertexSorting.DistanceFunction function;

    public RadixVertexSorting(VertexSorting.DistanceFunction function) {
        this.function = function;
    }

    @Override
    public int[] sort(Vector3f[] vectors) {
        float[] distances = new float[vectors.length];
        for (int i = 0; i < vectors.length; i++) distances[i] = function.apply(vectors[i]);
        return QuadSorting.descending(distances);
    }
}
