package com.redondoguibi.direct.backend;

import static org.junit.jupiter.api.Assertions.*;

import com.mojang.blaze3d.vertex.VertexFormat;

import org.junit.jupiter.api.Test;

class StaleResortTest {
    private static Dx12Shadow.Mesh mesh(int quads, VertexFormat.IndexType type) {
        var mesh = new Dx12Shadow.Mesh();
        mesh.indexCount = quads * 6;
        mesh.indexType = type;
        return mesh;
    }

    @Test
    void aResortOfTheCurrentMeshIsAccepted() {
        // MeshData.SortState writes 6 indices per quad of the mesh's own index type.
        assertTrue(Dx12Shadow.resortMatches(mesh(100, VertexFormat.IndexType.SHORT), 100 * 6 * 2));
        assertTrue(Dx12Shadow.resortMatches(mesh(20_000, VertexFormat.IndexType.INT), 20_000 * 6 * 4));
    }

    @Test
    void aResortOfASupersededMeshIsIgnored() {
        // The rebuild added quads; the resort was computed for the old 100.
        assertFalse(Dx12Shadow.resortMatches(mesh(140, VertexFormat.IndexType.SHORT), 100 * 6 * 2));
        // Fewer quads now: the old buffer would point at vertices that no longer exist.
        assertFalse(Dx12Shadow.resortMatches(mesh(60, VertexFormat.IndexType.SHORT), 100 * 6 * 2));
        // The rebuild crossed 65536 vertices and switched to 32-bit indices.
        assertFalse(Dx12Shadow.resortMatches(mesh(16_384, VertexFormat.IndexType.INT), 16_000 * 6 * 2));
        // Never uploaded.
        assertFalse(Dx12Shadow.resortMatches(new Dx12Shadow.Mesh(), 600));
    }
}
