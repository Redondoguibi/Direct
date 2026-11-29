package com.redondoguibi.direct.optimization;

/** One section layer stored in the GL terrain arena. Render thread only. */
final class GlTerrainMesh {
    final int base, vertices, generation;
    final int[] start, count;
    final float[] minPlane, maxPlane;

    GlTerrainMesh(int base, int vertices, int generation, int[] start, int[] count, float[] minPlane, float[] maxPlane) {
        this.base = base;
        this.vertices = vertices;
        this.generation = generation;
        this.start = start;
        this.count = count;
        this.minPlane = minPlane;
        this.maxPlane = maxPlane;
    }

    static GlTerrainMesh of(GlTerrainPacker.Packed packed, int base, int generation) {
        return new GlTerrainMesh(base, packed.vertices, generation, packed.start.clone(), packed.count.clone(),
                packed.minPlane.clone(), packed.maxPlane.clone());
    }
}
