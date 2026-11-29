package com.redondoguibi.direct.optimization;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Random;

import org.joml.Matrix4f;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.lwjgl.glfw.GLFW;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL15C;
import org.lwjgl.opengl.GL20C;
import org.lwjgl.opengl.GL30C;
import org.lwjgl.opengl.GL33C;
import org.lwjgl.opengl.GL40C;
import org.lwjgl.opengl.GL41C;
import org.lwjgl.opengl.GL43C;
import org.lwjgl.system.MemoryUtil;

/**
 * Renders the same random section twice in a hidden OpenGL window: once like vanilla (BLOCK vertices, the vanilla
 * rendertype_solid / rendertype_cutout shaders, one glDrawElements with ChunkOffset) and once through Direct's GL
 * terrain (packed vertices, face-group culling, one glMultiDrawElementsIndirect). The images must match.
 */
@Tag("graphics")
class GlTerrainRenderTest {
    private static final int SIZE = 192, STRIDE = 32;

    @Test
    void packedMultiDrawMatchesVanillaDraw() {
        assertTrue(GLFW.glfwInit());
        long window = 0;
        try {
            GLFW.glfwDefaultWindowHints();
            GLFW.glfwWindowHint(GLFW.GLFW_VISIBLE, GLFW.GLFW_FALSE);
            GLFW.glfwWindowHint(GLFW.GLFW_CONTEXT_VERSION_MAJOR, 4);
            GLFW.glfwWindowHint(GLFW.GLFW_CONTEXT_VERSION_MINOR, 6);
            GLFW.glfwWindowHint(GLFW.GLFW_OPENGL_PROFILE, GLFW.GLFW_OPENGL_CORE_PROFILE);
            GLFW.glfwWindowHint(GLFW.GLFW_OPENGL_FORWARD_COMPAT, GLFW.GLFW_TRUE);
            window = GLFW.glfwCreateWindow(16, 16, "Direct GL terrain", 0, 0);
            assertNotEquals(0L, window);
            GLFW.glfwMakeContextCurrent(window);
            var caps = GL.createCapabilities();
            assertTrue(caps.OpenGL43 && caps.GL_ARB_shader_draw_parameters, "needs OpenGL 4.3 and shader draw parameters: " + GL11C.glGetString(GL11C.GL_VERSION));
            for (int layer : new int[] {0, 2}) {
                for (int view = 0; view < 4; view++) compare(layer, view);
            }
        } finally {
            if (window != 0) GLFW.glfwDestroyWindow(window);
            GLFW.glfwTerminate();
        }
    }

    @Test
    void multiDrawWithBaseInstanceRaisesNoError() {
        assertTrue(GLFW.glfwInit());
        long window = 0;
        try {
            GLFW.glfwDefaultWindowHints();
            GLFW.glfwWindowHint(GLFW.GLFW_VISIBLE, GLFW.GLFW_FALSE);
            GLFW.glfwWindowHint(GLFW.GLFW_CONTEXT_VERSION_MAJOR, 4);
            GLFW.glfwWindowHint(GLFW.GLFW_CONTEXT_VERSION_MINOR, Integer.getInteger("glterrain.minor", 6));
            GLFW.glfwWindowHint(GLFW.GLFW_OPENGL_PROFILE, GLFW.GLFW_OPENGL_CORE_PROFILE);
            GLFW.glfwWindowHint(GLFW.GLFW_OPENGL_FORWARD_COMPAT, GLFW.GLFW_TRUE);
            GLFW.glfwWindowHint(GLFW.GLFW_OPENGL_DEBUG_CONTEXT, GLFW.GLFW_TRUE);
            window = GLFW.glfwCreateWindow(16, 16, "Direct GL terrain", 0, 0);
            assertNotEquals(0L, window);
            GLFW.glfwMakeContextCurrent(window);
            GL.createCapabilities();
            int program = program(GlTerrain.VERTEX, GlTerrain.fragmentSource(0), null);
            int vao = GL30C.glGenVertexArrays(), vbo = GL15C.glGenBuffers(), ibo = GL15C.glGenBuffers();
            int instance = GL15C.glGenBuffers(), indirect = GL15C.glGenBuffers();
            GL30C.glBindVertexArray(vao);
            GL15C.glBindBuffer(GL15C.GL_ELEMENT_ARRAY_BUFFER, ibo);
            ByteBuffer indices = quadIndices(16384, false);
            GL15C.glBufferData(GL15C.GL_ELEMENT_ARRAY_BUFFER, indices, GL15C.GL_STATIC_DRAW);
            GL15C.glBindBuffer(GL15C.GL_ARRAY_BUFFER, vbo);
            GL15C.glBufferData(GL15C.GL_ARRAY_BUFFER, 1 << 20, GL15C.GL_STATIC_DRAW);
            GL20C.glEnableVertexAttribArray(0);
            GL20C.glVertexAttribPointer(0, 3, GL11C.GL_UNSIGNED_SHORT, false, GlTerrainPacker.STRIDE, 0L);
            GL20C.glEnableVertexAttribArray(1);
            GL30C.glVertexAttribIPointer(1, 1, GL11C.GL_UNSIGNED_SHORT, GlTerrainPacker.STRIDE, 6L);
            GL20C.glEnableVertexAttribArray(2);
            GL20C.glVertexAttribPointer(2, 4, GL11C.GL_UNSIGNED_BYTE, true, GlTerrainPacker.STRIDE, 8L);
            GL20C.glEnableVertexAttribArray(3);
            GL20C.glVertexAttribPointer(3, 2, GL11C.GL_FLOAT, false, GlTerrainPacker.STRIDE, 12L);
            GL15C.glBindBuffer(GL15C.GL_ARRAY_BUFFER, instance);
            GL15C.glBufferData(GL15C.GL_ARRAY_BUFFER, 12 * 8, GL15C.GL_STREAM_DRAW);
            GL20C.glEnableVertexAttribArray(4);
            GL20C.glVertexAttribPointer(4, 3, GL11C.GL_FLOAT, false, 12, 0L);
            GL33C.glVertexAttribDivisor(4, 1);
            GL15C.glBindBuffer(GL15C.GL_ARRAY_BUFFER, 0);
            ByteBuffer commands = MemoryUtil.memAlloc(5 * 20);
            for (int i = 0; i < 5; i++) commands.putInt(36).putInt(1).putInt(0).putInt(i * 24).putInt(i);
            commands.flip();
            GL15C.glBindBuffer(GL40C.GL_DRAW_INDIRECT_BUFFER, indirect);
            GL15C.glBufferData(GL40C.GL_DRAW_INDIRECT_BUFFER, commands, GL15C.GL_STREAM_DRAW);
            GL20C.glUseProgram(program);
            while (GL11C.glGetError() != GL11C.GL_NO_ERROR) { }
            // Immutable storage written with glBufferSubData, as the renderer does: never re-specified.
            int fixed = GL15C.glGenBuffers();
            GL15C.glBindBuffer(GL40C.GL_DRAW_INDIRECT_BUFFER, fixed);
            org.lwjgl.opengl.GL44C.glBufferStorage(GL40C.GL_DRAW_INDIRECT_BUFFER, 4096, org.lwjgl.opengl.GL44C.GL_DYNAMIC_STORAGE_BIT);
            var immutable = new StringBuilder();
            for (int round = 0; round < 6; round++) {
                GL15C.glBindBuffer(GL15C.GL_ARRAY_BUFFER, instance);
                GL15C.glBufferData(GL15C.GL_ARRAY_BUFFER, 12 * (8 + round), GL15C.GL_STREAM_DRAW);
                GL15C.glBindBuffer(GL15C.GL_ARRAY_BUFFER, 0);
                GL15C.glBufferSubData(GL40C.GL_DRAW_INDIRECT_BUFFER, round * 100L, commands);
                GL43C.glMultiDrawElementsIndirect(GL11C.GL_TRIANGLES, GL11C.GL_UNSIGNED_SHORT, round * 100L, 5, 0);
                immutable.append(GL11C.glGetError()).append(' ');
            }
            assertEquals("0 0 0 0 0 0 ", immutable.toString(), "immutable indirect buffer on " + GL11C.glGetString(GL11C.GL_VERSION));
            // Intel UHD 630 (31.0.101.2140): once an indirect buffer that was drawn from is re-specified with
            // glBufferData, every later glMultiDrawElementsIndirect from it fails with GL_INVALID_OPERATION.
            // The renderer therefore never re-specifies its indirect buffer; this records the driver behaviour.
            GL15C.glBindBuffer(GL40C.GL_DRAW_INDIRECT_BUFFER, indirect);
            GL43C.glMultiDrawElementsIndirect(GL11C.GL_TRIANGLES, GL11C.GL_UNSIGNED_SHORT, 0L, 5, 0);
            assertEquals(GL11C.GL_NO_ERROR, GL11C.glGetError(), "first draw from a mutable indirect buffer");
            GL15C.glDeleteBuffers(fixed);
            MemoryUtil.memFree(indices);
            MemoryUtil.memFree(commands);
        } finally {
            if (window != 0) GLFW.glfwDestroyWindow(window);
            GLFW.glfwTerminate();
        }
    }

    private static void compare(int layer, int view) {
        Random random = new Random(42 + view * 7 + layer);
        ByteBuffer vertices = section(random, layer);
        int vertexCount = vertices.remaining() / STRIDE;
        Matrix4f modelView = new Matrix4f().rotateX((float) Math.toRadians(20 + view * 15))
                .rotateY((float) Math.toRadians(-30 + view * 70));
        Matrix4f projection = new Matrix4f().perspective((float) Math.toRadians(70), 1, 0.05f, 400);
        // Two sections: the second exercises baseInstance / gl_DrawID > 0.
        float[][] offsets = {
                rotateBack(modelView, new float[] {-1.5f + view * 0.5f, -0.75f + view * 0.25f, -9.75f - view * 2}),
                rotateBack(modelView, new float[] {9f - view, 4.5f, -24f - view * 3})};
        int atlas = atlas(random), lightmap = lightmap();
        int[] fbo = framebuffer();
        ByteBuffer expected = render(fbo, () -> drawVanilla(layer, vertices, vertexCount, modelView, projection, offsets, atlas, lightmap));
        for (boolean drawId : new boolean[] {false, true}) {
            ByteBuffer actual = render(fbo, () -> drawPacked(layer, vertices, vertexCount, modelView, projection, offsets, atlas, lightmap, drawId));
            assertSame(expected, actual, layer, view, drawId);
            MemoryUtil.memFree(actual);
        }
        GL11C.glDeleteTextures(new int[] {atlas, lightmap, fbo[1]});
        GL30C.glDeleteFramebuffers(fbo[0]);
        GL30C.glDeleteRenderbuffers(fbo[2]);
        MemoryUtil.memFree(expected);
    }

    private static void assertSame(ByteBuffer expected, ByteBuffer actual, int layer, int view, boolean drawId) {
        int differing = 0, covered = 0;
        for (int i = 0; i < SIZE * SIZE; i++) {
            int a = expected.getInt(i * 4), b = actual.getInt(i * 4);
            if (a != 0xFF000000) covered++;
            if (a != b) {
                for (int c = 0; c < 4; c++) {
                    if (Math.abs((a >> c * 8 & 255) - (b >> c * 8 & 255)) > 1) { differing++; break; }
                }
            }
        }
        assertTrue(covered > SIZE * SIZE / 20, "the section must cover the view (" + covered + " pixels)");
        assertEquals(0, differing, "layer " + layer + " view " + view + (drawId ? " gl_DrawID" : " baseInstance") + ": "
                + differing + " of " + covered + " pixels differ");
    }

    /** Places the section in front of the camera whatever the rotation: the offset is given in view space. */
    private static float[] rotateBack(Matrix4f modelView, float[] viewSpace) {
        var inverse = new Matrix4f(modelView).invert();
        var p = inverse.transformDirection(new org.joml.Vector3f(viewSpace[0], viewSpace[1], viewSpace[2] - 6));
        return new float[] {p.x - 8, p.y - 8, p.z - 8};
    }

    /** Unit cubes (all six faces), a few slabs and a cross plant, BLOCK format, section-local. */
    private static ByteBuffer section(Random random, int layer) {
        ByteBuffer out = ByteBuffer.allocateDirect(4096 * 4 * STRIDE).order(ByteOrder.nativeOrder());
        for (int cube = 0; cube < 60; cube++) {
            float x = random.nextInt(16), y = random.nextInt(16), z = random.nextInt(16);
            float height = random.nextInt(3) == 0 ? 0.5f : 1;
            box(out, random, x, y, z, x + 1, y + height, z + 1);
        }
        for (int plant = 0; plant < 6; plant++) {
            float x = random.nextInt(16), y = random.nextInt(16), z = random.nextInt(16);
            int u = random.nextInt(4), v = random.nextInt(4);
            quad(out, random, u, v, new float[] {x, y, z, x + 1, y, z + 1, x + 1, y + 1, z + 1, x, y + 1, z});
            quad(out, random, u, v, new float[] {x + 1, y, z, x, y, z + 1, x, y + 1, z + 1, x + 1, y + 1, z});
        }
        out.flip();
        return out;
    }

    private static void box(ByteBuffer out, Random random, float x0, float y0, float z0, float x1, float y1, float z1) {
        int u = random.nextInt(4), v = random.nextInt(4);
        quad(out, random, u, v, new float[] {x0, y1, z1, x1, y1, z1, x1, y1, z0, x0, y1, z0}); // up
        quad(out, random, u, v, new float[] {x0, y0, z0, x1, y0, z0, x1, y0, z1, x0, y0, z1}); // down
        quad(out, random, u, v, new float[] {x1, y0, z0, x0, y0, z0, x0, y1, z0, x1, y1, z0}); // north
        quad(out, random, u, v, new float[] {x0, y0, z1, x1, y0, z1, x1, y1, z1, x0, y1, z1}); // south
        quad(out, random, u, v, new float[] {x0, y0, z0, x0, y0, z1, x0, y1, z1, x0, y1, z0}); // west
        quad(out, random, u, v, new float[] {x1, y0, z1, x1, y0, z0, x1, y1, z0, x1, y1, z1}); // east
    }

    private static void quad(ByteBuffer out, Random random, int sx, int sy, float[] p) {
        float[][] uv = {{0, 1}, {1, 1}, {1, 0}, {0, 0}};
        int color = 0xFF000000 | random.nextInt(0x1000000);
        for (int v = 0; v < 4; v++) {
            int at = out.position();
            out.putFloat(at, p[v * 3]).putFloat(at + 4, p[v * 3 + 1]).putFloat(at + 8, p[v * 3 + 2]);
            out.putInt(at + 12, color);
            out.putFloat(at + 16, (sx + uv[v][0]) / 4f).putFloat(at + 20, (sy + uv[v][1]) / 4f);
            out.putShort(at + 24, (short) (random.nextInt(16) * 16)).putShort(at + 26, (short) (random.nextInt(16) * 16));
            out.put(at + 28, (byte) 0).put(at + 29, (byte) 127).put(at + 30, (byte) 0);
            out.position(at + STRIDE);
        }
    }

    private interface Draw { void run(); }

    private static ByteBuffer render(int[] fbo, Draw draw) {
        GL30C.glBindFramebuffer(GL30C.GL_FRAMEBUFFER, fbo[0]);
        GL11C.glViewport(0, 0, SIZE, SIZE);
        GL11C.glClearColor(0, 0, 0, 1);
        GL11C.glClearDepth(1);
        GL11C.glClear(GL11C.GL_COLOR_BUFFER_BIT | GL11C.GL_DEPTH_BUFFER_BIT);
        GL11C.glEnable(GL11C.GL_DEPTH_TEST);
        GL11C.glDepthFunc(GL11C.GL_LEQUAL);
        GL11C.glEnable(GL11C.GL_CULL_FACE);
        while (GL11C.glGetError() != GL11C.GL_NO_ERROR) { }
        draw.run();
        assertEquals(GL11C.GL_NO_ERROR, GL11C.glGetError(), "GL error during the draw");
        ByteBuffer pixels = MemoryUtil.memAlloc(SIZE * SIZE * 4);
        GL11C.glReadPixels(0, 0, SIZE, SIZE, GL11C.GL_RGBA, GL11C.GL_UNSIGNED_BYTE, pixels);
        GL30C.glBindFramebuffer(GL30C.GL_FRAMEBUFFER, 0);
        return pixels;
    }

    private static void drawVanilla(int layer, ByteBuffer vertices, int vertexCount, Matrix4f modelView, Matrix4f projection,
            float[][] offsets, int atlas, int lightmap) {
        String vertex = """
                #version 150
                in vec3 Position;
                in vec4 Color;
                in vec2 UV0;
                in ivec2 UV2;
                in vec3 Normal;
                uniform sampler2D Sampler2;
                uniform mat4 ModelViewMat;
                uniform mat4 ProjMat;
                uniform vec3 ChunkOffset;
                uniform int FogShape;
                out float vertexDistance;
                out vec4 vertexColor;
                out vec2 texCoord0;
                float fog_distance(vec3 pos, int shape) {
                    if (shape == 0) {
                        return length(pos);
                    } else {
                        float distXZ = length(pos.xz);
                        float distY = abs(pos.y);
                        return max(distXZ, distY);
                    }
                }
                vec4 minecraft_sample_lightmap(sampler2D lightMap, ivec2 uv) {
                    return texture(lightMap, clamp(uv / 256.0, vec2(0.5 / 16.0), vec2(15.5 / 16.0)));
                }
                void main() {
                    vec3 pos = Position + ChunkOffset;
                    gl_Position = ProjMat * ModelViewMat * vec4(pos, 1.0);
                    vertexDistance = fog_distance(pos, FogShape);
                    vertexColor = Color * minecraft_sample_lightmap(Sampler2, UV2);
                    texCoord0 = UV0;
                }
                """;
        String fragment = GlTerrain.fragmentSource(layer).replace("#version 330 core", "#version 150");
        int program = program(vertex, fragment, new String[] {"Position", "Color", "UV0", "UV2", "Normal"});
        GL20C.glUseProgram(program);
        uniforms(program, modelView, projection);
        bindTextures(atlas, lightmap);
        int vao = GL30C.glGenVertexArrays(), vbo = GL15C.glGenBuffers(), ibo = GL15C.glGenBuffers();
        GL30C.glBindVertexArray(vao);
        GL15C.glBindBuffer(GL15C.GL_ARRAY_BUFFER, vbo);
        GL15C.glBufferData(GL15C.GL_ARRAY_BUFFER, vertices, GL15C.GL_STATIC_DRAW);
        GL20C.glEnableVertexAttribArray(0);
        GL20C.glVertexAttribPointer(0, 3, GL11C.GL_FLOAT, false, STRIDE, 0);
        GL20C.glEnableVertexAttribArray(1);
        GL20C.glVertexAttribPointer(1, 4, GL11C.GL_UNSIGNED_BYTE, true, STRIDE, 12);
        GL20C.glEnableVertexAttribArray(2);
        GL20C.glVertexAttribPointer(2, 2, GL11C.GL_FLOAT, false, STRIDE, 16);
        GL20C.glEnableVertexAttribArray(3);
        GL30C.glVertexAttribIPointer(3, 2, GL11C.GL_SHORT, STRIDE, 24);
        GL20C.glEnableVertexAttribArray(4);
        GL20C.glVertexAttribPointer(4, 3, GL11C.GL_BYTE, true, STRIDE, 28);
        ByteBuffer indices = quadIndices(vertexCount / 4, true);
        GL15C.glBindBuffer(GL15C.GL_ELEMENT_ARRAY_BUFFER, ibo);
        GL15C.glBufferData(GL15C.GL_ELEMENT_ARRAY_BUFFER, indices, GL15C.GL_STATIC_DRAW);
        for (float[] offset : offsets) {
            GL20C.glUniform3f(GL20C.glGetUniformLocation(program, "ChunkOffset"), offset[0], offset[1], offset[2]);
            GL11C.glDrawElements(GL11C.GL_TRIANGLES, vertexCount / 4 * 6, GL11C.GL_UNSIGNED_INT, 0);
        }
        GL30C.glBindVertexArray(0);
        GL15C.glDeleteBuffers(new int[] {vbo, ibo});
        GL30C.glDeleteVertexArrays(vao);
        GL20C.glDeleteProgram(program);
        MemoryUtil.memFree(indices);
    }

    private static void drawPacked(int layer, ByteBuffer vertices, int vertexCount, Matrix4f modelView, Matrix4f projection,
            float[][] offsets, int atlas, int lightmap, boolean drawId) {
        GlTerrainPacker.Packed packed = GlTerrainPacker.pack(vertices, vertexCount, STRIDE, 0, 12, 16, 24, layer);
        assertNotNull(packed);
        int base = 4; // a non-zero base vertex, as in the arena
        GlTerrainMesh mesh = GlTerrainMesh.of(packed, base, 1);
        GlTerrainCulling culling = new GlTerrainCulling();
        float[] m = new float[16];
        new Matrix4f(projection).mul(modelView).get(m);
        culling.update(m);
        ByteBuffer commands = MemoryUtil.memAlloc(64 * 20);
        ByteBuffer perDraw = MemoryUtil.memAlloc(64 * 16);
        int[] draws = {0};
        for (int section = 0; section < offsets.length; section++) {
            float[] offset = offsets[section];
            int mask = culling.mask(mesh, offset[0], offset[1], offset[2]);
            assertNotEquals(GlTerrainCulling.ALL, mask, "some groups face away");
            int slot = section;
            GlTerrainCulling.runs(mesh, mask, (first, quads) -> {
                commands.putInt(quads * 6).putInt(1).putInt(0).putInt(base + first * 4).putInt(slot);
                perDraw.putFloat(offset[0]).putFloat(offset[1]).putFloat(offset[2]).putFloat(0);
                draws[0]++;
            });
        }
        commands.flip();
        perDraw.flip();
        int program = program(drawId ? GlTerrain.drawIdVertexSource() : GlTerrain.VERTEX, GlTerrain.fragmentSource(layer), null);
        GL41C.glProgramUniform1i(program, GL20C.glGetUniformLocation(program, "Sampler0"), 0);
        GL41C.glProgramUniform1i(program, GL20C.glGetUniformLocation(program, "Sampler2"), 1);
        GL20C.glUseProgram(program);
        uniforms(program, modelView, projection);
        bindTextures(atlas, lightmap);
        int vao = GL30C.glGenVertexArrays(), vbo = GL15C.glGenBuffers(), ibo = GL15C.glGenBuffers();
        int instance = GL15C.glGenBuffers(), indirect = GL15C.glGenBuffers();
        GL30C.glBindVertexArray(vao);
        GL15C.glBindBuffer(GL15C.GL_ELEMENT_ARRAY_BUFFER, ibo);
        ByteBuffer indices = quadIndices(16384, false);
        GL15C.glBufferData(GL15C.GL_ELEMENT_ARRAY_BUFFER, indices, GL15C.GL_STATIC_DRAW);
        GL15C.glBindBuffer(GL15C.GL_ARRAY_BUFFER, vbo);
        GL15C.glBufferData(GL15C.GL_ARRAY_BUFFER, (long) (base + vertexCount) * GlTerrainPacker.STRIDE, GL15C.GL_STATIC_DRAW);
        GL15C.glBufferSubData(GL15C.GL_ARRAY_BUFFER, (long) base * GlTerrainPacker.STRIDE, packed.data());
        GL20C.glEnableVertexAttribArray(0);
        GL20C.glVertexAttribPointer(0, 3, GL11C.GL_UNSIGNED_SHORT, false, GlTerrainPacker.STRIDE, 0L);
        GL20C.glEnableVertexAttribArray(1);
        GL30C.glVertexAttribIPointer(1, 1, GL11C.GL_UNSIGNED_SHORT, GlTerrainPacker.STRIDE, 6L);
        GL20C.glEnableVertexAttribArray(2);
        GL20C.glVertexAttribPointer(2, 4, GL11C.GL_UNSIGNED_BYTE, true, GlTerrainPacker.STRIDE, 8L);
        GL20C.glEnableVertexAttribArray(3);
        GL20C.glVertexAttribPointer(3, 2, GL11C.GL_FLOAT, false, GlTerrainPacker.STRIDE, 12L);
        GL15C.glBindBuffer(GL15C.GL_ARRAY_BUFFER, instance);
        ByteBuffer origin = MemoryUtil.memAlloc(12 * offsets.length);
        for (float[] offset : offsets) origin.putFloat(offset[0]).putFloat(offset[1]).putFloat(offset[2]);
        origin.flip();
        GL15C.glBufferData(GL15C.GL_ARRAY_BUFFER, origin, GL15C.GL_STREAM_DRAW);
        GL20C.glEnableVertexAttribArray(4);
        GL20C.glVertexAttribPointer(4, 3, GL11C.GL_FLOAT, false, 12, 0L);
        GL33C.glVertexAttribDivisor(4, 1);
        GL15C.glBindBuffer(GL15C.GL_ARRAY_BUFFER, 0);
        int ssbo = GL15C.glGenBuffers();
        if (drawId) {
            GL15C.glBindBuffer(GL43C.GL_SHADER_STORAGE_BUFFER, ssbo);
            GL15C.glBufferData(GL43C.GL_SHADER_STORAGE_BUFFER, perDraw, GL15C.GL_STREAM_DRAW);
            GL30C.glBindBufferBase(GL43C.GL_SHADER_STORAGE_BUFFER, 0, ssbo);
            var counts = MemoryUtil.memAllocInt(draws[0]);
            var bases = MemoryUtil.memAllocInt(draws[0]);
            var starts = MemoryUtil.memCallocPointer(draws[0]);
            for (int i = 0; i < draws[0]; i++) {
                counts.put(commands.getInt(i * 20));
                bases.put(commands.getInt(i * 20 + 12));
            }
            counts.flip();
            bases.flip();
            org.lwjgl.opengl.GL32C.glMultiDrawElementsBaseVertex(GL11C.GL_TRIANGLES, counts, GL11C.GL_UNSIGNED_SHORT, starts, bases);
            assertEquals(GL11C.GL_NO_ERROR, GL11C.glGetError(), "glMultiDrawElementsBaseVertex");
            GL30C.glBindBufferBase(GL43C.GL_SHADER_STORAGE_BUFFER, 0, 0);
            MemoryUtil.memFree(counts);
            MemoryUtil.memFree(bases);
            MemoryUtil.memFree(starts);
        } else {
            GL15C.glBindBuffer(GL40C.GL_DRAW_INDIRECT_BUFFER, indirect);
            GL15C.glBufferData(GL40C.GL_DRAW_INDIRECT_BUFFER, commands, GL15C.GL_STREAM_DRAW);
            GL43C.glMultiDrawElementsIndirect(GL11C.GL_TRIANGLES, GL11C.GL_UNSIGNED_SHORT, 0L, draws[0], 0);
            assertEquals(GL11C.GL_NO_ERROR, GL11C.glGetError(), "glMultiDrawElementsIndirect");
            GL15C.glBindBuffer(GL40C.GL_DRAW_INDIRECT_BUFFER, 0);
        }
        GL15C.glDeleteBuffers(ssbo);
        MemoryUtil.memFree(perDraw);
        GL30C.glBindVertexArray(0);
        GL15C.glDeleteBuffers(new int[] {vbo, ibo, instance, indirect});
        GL30C.glDeleteVertexArrays(vao);
        GL20C.glDeleteProgram(program);
        MemoryUtil.memFree(indices);
        MemoryUtil.memFree(commands);
        MemoryUtil.memFree(origin);
        packed.free();
    }

    private static int program(String vertex, String fragment, String[] attributes) {
        int program = GL20C.glCreateProgram();
        for (int i = 0; attributes != null && i < attributes.length; i++) GL20C.glBindAttribLocation(program, i, attributes[i]);
        for (var source : new Object[][] {{GL20C.GL_VERTEX_SHADER, vertex}, {GL20C.GL_FRAGMENT_SHADER, fragment}}) {
            int shader = GL20C.glCreateShader((Integer) source[0]);
            GL20C.glShaderSource(shader, (String) source[1]);
            GL20C.glCompileShader(shader);
            assertEquals(GL11C.GL_TRUE, GL20C.glGetShaderi(shader, GL20C.GL_COMPILE_STATUS), GL20C.glGetShaderInfoLog(shader));
            GL20C.glAttachShader(program, shader);
        }
        GL20C.glLinkProgram(program);
        assertEquals(GL11C.GL_TRUE, GL20C.glGetProgrami(program, GL20C.GL_LINK_STATUS), GL20C.glGetProgramInfoLog(program));
        return program;
    }

    private static void uniforms(int program, Matrix4f modelView, Matrix4f projection) {
        float[] m = new float[16];
        GL20C.glUniformMatrix4fv(GL20C.glGetUniformLocation(program, "ModelViewMat"), false, modelView.get(m));
        GL20C.glUniformMatrix4fv(GL20C.glGetUniformLocation(program, "ProjMat"), false, projection.get(m));
        GL20C.glUniform1i(GL20C.glGetUniformLocation(program, "FogShape"), 1);
        GL20C.glUniform4f(GL20C.glGetUniformLocation(program, "ColorModulator"), 1, 0.95f, 0.9f, 1);
        GL20C.glUniform1f(GL20C.glGetUniformLocation(program, "FogStart"), 8);
        GL20C.glUniform1f(GL20C.glGetUniformLocation(program, "FogEnd"), 30);
        GL20C.glUniform4f(GL20C.glGetUniformLocation(program, "FogColor"), 0.6f, 0.7f, 0.9f, 1);
        if (GL20C.glGetUniformLocation(program, "Sampler0") >= 0 && GL20C.glGetUniformLocation(program, "ChunkOffset") >= 0) {
            GL20C.glUniform1i(GL20C.glGetUniformLocation(program, "Sampler0"), 0);
            GL20C.glUniform1i(GL20C.glGetUniformLocation(program, "Sampler2"), 1);
        }
    }

    private static void bindTextures(int atlas, int lightmap) {
        GL20C.glActiveTexture(GL20C.GL_TEXTURE0);
        GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, atlas);
        GL20C.glActiveTexture(GL20C.GL_TEXTURE1);
        GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, lightmap);
        GL20C.glActiveTexture(GL20C.GL_TEXTURE0);
    }

    private static ByteBuffer quadIndices(int quads, boolean wide) {
        ByteBuffer out = MemoryUtil.memAlloc(quads * 6 * (wide ? 4 : 2));
        for (int q = 0; q < quads; q++) {
            int v = q * 4;
            for (int i : new int[] {v, v + 1, v + 2, v + 2, v + 3, v}) {
                if (wide) out.putInt(i); else out.putShort((short) i);
            }
        }
        return out.flip();
    }

    /** 64x64 atlas of 16 sprites with random texels; cutout tests get transparent holes. */
    private static int atlas(Random random) {
        ByteBuffer pixels = MemoryUtil.memAlloc(64 * 64 * 4);
        for (int i = 0; i < 64 * 64; i++) {
            int alpha = random.nextInt(5) == 0 ? random.nextInt(40) : 255;
            pixels.putInt(i * 4, alpha << 24 | random.nextInt(0x1000000));
        }
        int texture = GL11C.glGenTextures();
        GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, texture);
        GL11C.glTexParameteri(GL11C.GL_TEXTURE_2D, GL11C.GL_TEXTURE_MIN_FILTER, GL11C.GL_NEAREST);
        GL11C.glTexParameteri(GL11C.GL_TEXTURE_2D, GL11C.GL_TEXTURE_MAG_FILTER, GL11C.GL_NEAREST);
        GL11C.glTexImage2D(GL11C.GL_TEXTURE_2D, 0, GL11C.GL_RGBA8, 64, 64, 0, GL11C.GL_RGBA, GL11C.GL_UNSIGNED_BYTE, pixels);
        MemoryUtil.memFree(pixels);
        return texture;
    }

    private static int lightmap() {
        ByteBuffer pixels = MemoryUtil.memAlloc(16 * 16 * 4);
        for (int y = 0; y < 16; y++) for (int x = 0; x < 16; x++)
            pixels.putInt((y * 16 + x) * 4, 0xFF000000 | (x * 16) << 16 | (y * 16) << 8 | 128 + x * 4);
        int texture = GL11C.glGenTextures();
        GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, texture);
        GL11C.glTexParameteri(GL11C.GL_TEXTURE_2D, GL11C.GL_TEXTURE_MIN_FILTER, GL11C.GL_LINEAR);
        GL11C.glTexParameteri(GL11C.GL_TEXTURE_2D, GL11C.GL_TEXTURE_MAG_FILTER, GL11C.GL_LINEAR);
        GL11C.glTexParameteri(GL11C.GL_TEXTURE_2D, GL11C.GL_TEXTURE_WRAP_S, 0x812F);
        GL11C.glTexParameteri(GL11C.GL_TEXTURE_2D, GL11C.GL_TEXTURE_WRAP_T, 0x812F);
        GL11C.glTexImage2D(GL11C.GL_TEXTURE_2D, 0, GL11C.GL_RGBA8, 16, 16, 0, GL11C.GL_RGBA, GL11C.GL_UNSIGNED_BYTE, pixels);
        MemoryUtil.memFree(pixels);
        return texture;
    }

    private static int[] framebuffer() {
        int fbo = GL30C.glGenFramebuffers(), color = GL11C.glGenTextures(), depth = GL30C.glGenRenderbuffers();
        GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, color);
        GL11C.glTexImage2D(GL11C.GL_TEXTURE_2D, 0, GL11C.GL_RGBA8, SIZE, SIZE, 0, GL11C.GL_RGBA, GL11C.GL_UNSIGNED_BYTE, (ByteBuffer) null);
        GL30C.glBindRenderbuffer(GL30C.GL_RENDERBUFFER, depth);
        GL30C.glRenderbufferStorage(GL30C.GL_RENDERBUFFER, GL30C.GL_DEPTH_COMPONENT24, SIZE, SIZE);
        GL30C.glBindFramebuffer(GL30C.GL_FRAMEBUFFER, fbo);
        GL30C.glFramebufferTexture2D(GL30C.GL_FRAMEBUFFER, GL30C.GL_COLOR_ATTACHMENT0, GL11C.GL_TEXTURE_2D, color, 0);
        GL30C.glFramebufferRenderbuffer(GL30C.GL_FRAMEBUFFER, GL30C.GL_DEPTH_ATTACHMENT, GL30C.GL_RENDERBUFFER, depth);
        assertEquals(GL30C.GL_FRAMEBUFFER_COMPLETE, GL30C.glCheckFramebufferStatus(GL30C.GL_FRAMEBUFFER));
        GL30C.glBindFramebuffer(GL30C.GL_FRAMEBUFFER, 0);
        return new int[] {fbo, color, depth};
    }
}
