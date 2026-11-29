package com.redondoguibi.direct.optimization;

/** Fields the GL terrain mixins add to vanilla classes. */
public final class GlTerrainHolders {
    private GlTerrainHolders() {}

    /** On MeshData: the compact copy packed by the meshing thread, freed when the mesh closes. */
    public interface Packed {
        GlTerrainPacker.Packed direct$glPacked();
        void direct$setGlPacked(GlTerrainPacker.Packed packed);
    }

    /** On CompiledSection: bit 0 solid, 1 cutout-mipped, 2 cutout, 3 translucent (cached; the layer set never changes). */
    public interface Compiled {
        int direct$glLayerMask();
    }

    /** On RenderSection: its solid, cutout-mipped and cutout buffers (the buffer map is final). */
    public interface Section {
        com.mojang.blaze3d.vertex.VertexBuffer[] direct$glBuffers();
    }

    /** On VertexBuffer: the arena copy of what vanilla uploaded last, and the pass that drew it. */
    public interface Buffer {
        Object direct$glMesh();
        void direct$setGlMesh(Object mesh);
        int direct$glDrawnPass();
        void direct$setGlDrawnPass(int pass);
        /** Generation in which a rebuild was requested to give this buffer a compact copy (at most once each). */
        int direct$glRequested();
        void direct$setGlRequested(int generation);
    }
}
