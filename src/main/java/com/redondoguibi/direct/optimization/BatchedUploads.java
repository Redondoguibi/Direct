package com.redondoguibi.direct.optimization;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.lwjgl.opengl.GL32C;
import org.lwjgl.system.MemoryUtil;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.blaze3d.vertex.VertexBuffer;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.redondoguibi.direct.backend.Dx12Shadow;

import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.ShaderInstance;

/**
 * One vertex upload per batched window and vertex format, instead of one per draw (feature
 * {@code iris.batched_entities}, OpenGL only; off unless {@code -Ddirect.batchingOneUpload=true}).
 *
 * <p>Vanilla's {@code RenderType.draw} sends each draw's vertices with its own {@code glBufferData} into the format's
 * shared buffer, which the driver has to orphan and reallocate every time: measured on the UHD 630, about half the CPU
 * time of a batched draw (a window drawn in layers makes about 110 of them). Here the window's draws are queued in
 * order; the vertices of every draw with sequential indices are copied one after another into a staging buffer per
 * format and mode, sent once, and each draw then runs vanilla's own steps ({@code setupRenderState},
 * {@code setDefaultUniforms}, {@code apply}, draw, {@code clear}, {@code clearRenderState}) with
 * {@code glDrawElementsBaseVertex} pointing at its own vertices. Same vertices, same indices, same state, same order:
 * only where the vertices come from changes. Draws with their own index buffer (sorted translucent types) and every
 * draw while the DX12 backend mirrors the frame (it follows vanilla's buffers) keep vanilla's path.
 *
 * <p>Measured on the UHD 630 (bench scene with 120 name tags, hybrid mode, where it applies): one upload per window
 * instead of ~53, but no FPS change, so it stays off by default; in the default DX12-only mode it never applies.
 * Render thread only.
 */
final class BatchedUploads {
    static final boolean ENABLED = Boolean.getBoolean("direct.batchingOneUpload");
    /** Distinct (format, mode) pairs with a buffer of their own; any other pair keeps vanilla's path. */
    static final int MAX_GROUPS = 16;

    private static RenderType[] types = new RenderType[64];
    private static MeshData[] meshes = new MeshData[64];
    private static int[] groupOf = new int[64], baseVertex = new int[64];
    private static int count;
    private static final List<Group> groups = new ArrayList<>();
    /** Diagnostics, read and reset by the batching report. */
    static long uploadsSaved, groupUploads;

    private static final class Group {
        final VertexFormat format;
        final VertexFormat.Mode mode;
        final VertexBuffer buffer = new VertexBuffer(VertexBuffer.Usage.DYNAMIC);
        ByteBufferBuilder staging;
        int vertices;

        Group(VertexFormat format, VertexFormat.Mode mode) {
            this.format = format;
            this.mode = mode;
        }
    }

    private BatchedUploads() {}

    /** Queues a draw; the window's draws run in this order at {@link #drawQueued()}. */
    static void add(RenderType type, MeshData mesh) {
        if (count == types.length) {
            int size = count * 2;
            types = Arrays.copyOf(types, size);
            meshes = Arrays.copyOf(meshes, size);
            groupOf = Arrays.copyOf(groupOf, size);
            baseVertex = Arrays.copyOf(baseVertex, size);
        }
        types[count] = type;
        meshes[count] = mesh;
        count++;
    }

    /** Whether the shared upload can be used now: OpenGL draws the frame by itself. */
    static boolean usable() {
        return ENABLED && !Dx12Shadow.ENABLED;
    }

    /** Draws every queued draw in order; the meshes are closed (also after a failure). */
    static void drawQueued() {
        int n = count;
        if (n == 0) return;
        try {
            boolean shared = plan(n);
            if (shared) upload(n);
            for (int i = 0; i < n; i++) {
                MeshData mesh = meshes[i];
                RenderType type = types[i];
                if (groupOf[i] < 0) type.draw(mesh); // vanilla: uploads and closes the mesh
                else draw(type, groups.get(groupOf[i]), baseVertex[i], mesh);
                meshes[i] = null; // closed; closing again after a failure is harmless
                types[i] = null;
            }
            if (shared) VertexBuffer.unbind();
        } finally {
            discard();
        }
    }

    /** Closes whatever is still queued (after a failure). */
    static void discard() {
        for (int i = 0; i < count; i++) {
            if (meshes[i] != null) meshes[i].close();
            meshes[i] = null;
            types[i] = null;
        }
        count = 0;
    }

    /** Assigns each draw a group and its first vertex there; returns whether any draw uses a group. */
    private static boolean plan(int n) {
        for (Group group : groups) group.vertices = 0;
        boolean any = false, usable = usable();
        for (int i = 0; i < n; i++) {
            groupOf[i] = -1;
            MeshData mesh = meshes[i];
            if (!usable || mesh.indexBuffer() != null) continue;
            MeshData.DrawState state = mesh.drawState();
            int vertices = state.vertexCount();
            if (vertices <= 0 || !sequential(state.mode())) continue;
            int g = group(state.format(), state.mode());
            if (g < 0) continue;
            Group group = groups.get(g);
            if ((long) (group.vertices + vertices) * state.format().getVertexSize() > Integer.MAX_VALUE / 2) continue;
            groupOf[i] = g;
            baseVertex[i] = group.vertices;
            group.vertices += vertices;
            any = true;
        }
        return any;
    }

    /** Modes whose sequential indices restart for each draw: base vertex shifts them onto the draw's own vertices. */
    static boolean sequential(VertexFormat.Mode mode) {
        return mode == VertexFormat.Mode.QUADS || mode == VertexFormat.Mode.TRIANGLES || mode == VertexFormat.Mode.LINES
                || mode == VertexFormat.Mode.DEBUG_LINES;
    }

    private static int group(VertexFormat format, VertexFormat.Mode mode) {
        for (int g = 0; g < groups.size(); g++) {
            Group group = groups.get(g);
            if (group.format == format && group.mode == mode) return g;
        }
        if (groups.size() == MAX_GROUPS) return -1;
        groups.add(new Group(format, mode));
        return groups.size() - 1;
    }

    /** Copies each group's vertices one after another and sends them with one upload per group. */
    private static void upload(int n) {
        for (int g = 0; g < groups.size(); g++) {
            Group group = groups.get(g);
            if (group.vertices == 0) continue;
            int stride = group.format.getVertexSize();
            if (group.staging == null) group.staging = new ByteBufferBuilder(Math.max(1 << 16, group.vertices * stride));
            int draws = 0;
            try {
                long target = group.staging.reserve(group.vertices * stride);
                for (int i = 0; i < n; i++) {
                    if (groupOf[i] != g) continue;
                    MeshData mesh = meshes[i];
                    long bytes = (long) mesh.drawState().vertexCount() * stride;
                    MemoryUtil.memCopy(MemoryUtil.memAddress(mesh.vertexBuffer()), target + (long) baseVertex[i] * stride, bytes);
                    draws++;
                }
                ByteBufferBuilder.Result result = group.staging.build();
                if (result == null) continue;
                MeshData combined = new MeshData(result, new MeshData.DrawState(group.format, group.vertices,
                        group.mode.indexCount(group.vertices), group.mode, VertexFormat.IndexType.least(group.vertices)));
                group.buffer.bind();
                group.buffer.upload(combined); // closes the combined mesh: the staging space is free again
            } catch (Throwable failure) {
                // A half-written staging buffer would shift the next window's vertices: start over with a new one.
                group.staging.close();
                group.staging = null;
                throw failure;
            }
            groupUploads++;
            uploadsSaved += draws - 1;
        }
    }

    /**
     * Vanilla's RenderType.draw, BufferUploader._drawWithShader, VertexBuffer._drawWithShader and draw (render thread),
     * with the vertices at {@code base} of the group's buffer instead of uploaded on their own.
     */
    private static void draw(RenderType type, Group group, int base, MeshData mesh) {
        int vertices = mesh.drawState().vertexCount();
        type.setupRenderState();
        // What BufferUploader.upload would have shown the animated-texture tracking (feature
        // sodium.animate_visible_textures): the mesh, with this type's textures bound.
        AnimationTracking.onImmediateUpload(mesh);
        mesh.close(); // its vertices are already in the group's buffer
        group.buffer.bind();
        ShaderInstance shader = RenderSystem.getShader();
        if (shader != null) {
            shader.setDefaultUniforms(group.mode, RenderSystem.getModelViewMatrix(), RenderSystem.getProjectionMatrix(),
                    Minecraft.getInstance().getWindow());
            shader.apply();
            GL32C.glDrawElementsBaseVertex(group.mode.asGLMode, group.mode.indexCount(vertices),
                    RenderSystem.getSequentialBuffer(group.mode).type().asGLType, 0L, base);
            shader.clear();
        }
        type.clearRenderState();
    }
}
