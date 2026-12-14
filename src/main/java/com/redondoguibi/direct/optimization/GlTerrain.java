package com.redondoguibi.direct.optimization;

import java.nio.ByteBuffer;
import java.util.List;

import org.joml.Matrix4f;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL15C;
import org.lwjgl.opengl.GL20C;
import org.lwjgl.opengl.GL30C;
import org.lwjgl.opengl.GL31C;
import org.lwjgl.opengl.GL33C;
import org.lwjgl.opengl.GL40C;
import org.lwjgl.opengl.GL43C;
import org.lwjgl.opengl.GLCapabilities;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;

import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.VertexBuffer;
import com.redondoguibi.direct.ClientConfig;
import com.redondoguibi.direct.Direct;

import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.ShaderInstance;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceLocation;

/**
 * Direct's OpenGL terrain path for the solid, cutout-mipped and cutout layers while the DX12 terrain is not in use
 * (the techniques of Sodium's chunk renderer): compact 20-byte vertices in one arena buffer, quads grouped by facing
 * so back-facing groups are never submitted, and one {@code glMultiDrawElementsIndirect} per layer instead of a
 * uniform upload, VAO bind and draw per section. Shading reproduces the vanilla core shaders exactly, and the path
 * stays off when a resource pack replaces any of them.
 *
 * <p>Consistency: a section layer's compact copy is attached to the vanilla {@link VertexBuffer} in the same
 * {@code upload} call that fills it, so it always matches what vanilla would draw. Any visible section layer without a
 * copy (arena full, mesh outside the packed range, compiled before the path turned on) is drawn by vanilla in the
 * same pass. Render thread only, except {@link #shouldPack()}.
 */
public final class GlTerrain {
    static final int LAYERS = 3;
    private static final int MAX_QUADS_PER_DRAW = 16384; // 65536 vertices: 16-bit shared indices
    private static final int COMMAND_BYTES = 20, INSTANCE_BYTES = 12;
    private static final long INITIAL_ARENA_BYTES = 64L << 20, MAX_ARENA_BYTES = 1L << 30;
    private static final String[] SHADER_FILES = {
            "shaders/core/rendertype_solid.json", "shaders/core/rendertype_solid.vsh", "shaders/core/rendertype_solid.fsh",
            "shaders/core/rendertype_cutout_mipped.json", "shaders/core/rendertype_cutout_mipped.vsh",
            "shaders/core/rendertype_cutout_mipped.fsh", "shaders/core/rendertype_cutout.json",
            "shaders/core/rendertype_cutout.vsh", "shaders/core/rendertype_cutout.fsh",
            "shaders/include/fog.glsl", "shaders/include/light.glsl"};

    private static final int MAX_ADOPTIONS_PER_FRAME = 24;
    private static int adoptions;
    private static volatile boolean packing;
    private static boolean active, initialized, failed;
    private static int generation = 1, pass, currentPass;
    private static int vao, arenaBuffer, indexBuffer, instanceBuffer, indirectBuffer;
    private static boolean pointersDirty = true;
    private static GlTerrainArena arena;
    // Slots 0-2 read ChunkOffset per instance (loop / indirect); 3-5 per draw through gl_DrawID (multidraw).
    private static final int[] programs = new int[LAYERS * 2];
    private static final int[][] locations = new int[LAYERS * 2][7];
    private static ByteBuffer commands, instances;
    private static final GlTerrainCulling culling = new GlTerrainCulling();
    private static final Matrix4f viewProjection = new Matrix4f();
    private static final float[] matrix = new float[16];
    private static Object checkedShader;
    private static boolean vanillaShaders;
    private static long drawnSections, fallbackSections, draws, frames;

    private GlTerrain() {}

    /** Meshing threads: whether to attach compact copies to the opaque layers they compile. */
    public static boolean shouldPack() { return packing; }

    public static boolean active() { return active; }

    /** Start of LevelRenderer.renderLevel: decides this frame's path and handles switching. */
    public static void beginFrame() {
        boolean wanted = wanted() && ensureInitialized();
        if (wanted != active) {
            active = wanted;
            packing = wanted;
            if (!wanted) {
                // Compact copies of the old generation are ignored and never released into the new arena.
                generation++;
                arena = new GlTerrainArena(arena == null ? 0 : arena.capacity());
            }
            Direct.LOGGER.info("Direct GL terrain {}", wanted ? "active" : "inactive");
        }
        frameCounter++;
        if (active) frames++;
        adoptions = 0;
        if ((DEBUG || com.redondoguibi.direct.GpuStageProfiler.ENABLED) && System.nanoTime() - lastSummary > 20_000_000_000L) {
            lastSummary = System.nanoTime();
            Direct.LOGGER.info("Direct GL terrain: {}; {} arena allocations, {} us in total, slowest {} us", summary(),
                    allocations, allocationNanos / 1000, slowestAllocationNanos / 1000);
            drawnSections = fallbackSections = draws = frames = 0;
            allocations = allocationNanos = slowestAllocationNanos = 0;
        }
    }

    private static long lastSummary = System.nanoTime(), frameCounter;

    private static boolean wanted() {
        if (failed) return false;
        try {
            if (ClientConfig.ENABLE_DX12.get() && com.redondoguibi.direct.Dx12GlInterop.drawsTerrain()) return false;
        } catch (RuntimeException notLoaded) {
            return false;
        }
        // DX12 alone draws only what goes through blaze3d: this path's own GL draws exist only while OpenGL presents.
        if (com.redondoguibi.direct.backend.Dx12Shadow.ENABLED && !com.redondoguibi.direct.backend.Dx12Shadow.glPresents()) return false;
        return vanillaShaders();
    }

    /** The path reproduces the vanilla shaders, so it only runs while no resource pack replaces them. */
    private static boolean vanillaShaders() {
        var minecraft = Minecraft.getInstance();
        ShaderInstance current = net.minecraft.client.renderer.GameRenderer.getRendertypeSolidShader();
        if (current == checkedShader) return vanillaShaders;
        checkedShader = current;
        vanillaShaders = true;
        var resources = minecraft.getResourceManager();
        for (String file : SHADER_FILES) {
            // The top-priority copy must be byte-identical to the vanilla one: libraries such as Moonlight add a pack of
            // their own that carries unchanged copies of core files, which must not switch this path off.
            var stack = resources.getResourceStack(ResourceLocation.withDefaultNamespace(file));
            String reason = null;
            if (stack.isEmpty()) reason = "is missing";
            else if (!"vanilla".equals(stack.get(0).sourcePackId())) reason = "has no vanilla copy";
            else if (stack.size() > 1) {
                var top = stack.get(stack.size() - 1);
                try (var base = stack.get(0).open(); var over = top.open()) {
                    if (!java.util.Arrays.equals(base.readAllBytes(), over.readAllBytes()))
                        reason = "is replaced by resource pack '" + top.sourcePackId() + "'";
                } catch (java.io.IOException exception) {
                    reason = "could not be compared (" + exception.getMessage() + ")";
                }
            }
            if (reason != null) {
                Direct.LOGGER.info("Direct GL terrain stays off: {} {}", file, reason);
                vanillaShaders = false;
                break;
            }
        }
        return vanillaShaders;
    }

    private static boolean ensureInitialized() {
        if (initialized) return true;
        if (failed) return false;
        try {
            GLCapabilities caps = GL.getCapabilities();
            boolean indirect = caps.OpenGL43 || (caps.GL_ARB_multi_draw_indirect && caps.GL_ARB_base_instance && caps.OpenGL40);
            if (!indirect || !caps.OpenGL33 || caps.glMultiDrawElementsIndirect == 0L) {
                fail("OpenGL 4.3 multi-draw indirect is unavailable (" + GL11C.glGetString(GL11C.GL_VERSION) + ")", null);
                return false;
            }
            for (int layer = 0; layer < LAYERS; layer++) programs[layer] = createProgram(layer, false);
            multiDraw = "multidraw".equals(DRAW_MODE) && (caps.OpenGL46 || caps.GL_ARB_shader_draw_parameters);
            if (multiDraw) {
                try {
                    for (int layer = 0; layer < LAYERS; layer++) programs[LAYERS + layer] = createProgram(layer, true);
                    offsetAlignment = Math.max(16, GL11C.glGetInteger(GL43C.GL_SHADER_STORAGE_BUFFER_OFFSET_ALIGNMENT));
                } catch (RuntimeException exception) {
                    Direct.LOGGER.warn("Direct GL terrain: gl_DrawID programs unavailable, drawing sections one by one", exception);
                    multiDraw = false;
                }
            }
            vao = GL30C.glGenVertexArrays();
            arenaBuffer = GL15C.glGenBuffers();
            indexBuffer = GL15C.glGenBuffers();
            instanceBuffer = GL15C.glGenBuffers();
            int capacity = (int) (INITIAL_ARENA_BYTES / GlTerrainPacker.STRIDE);
            GL15C.glBindBuffer(GL31C.GL_COPY_WRITE_BUFFER, arenaBuffer);
            GL15C.glBufferData(GL31C.GL_COPY_WRITE_BUFFER, (long) capacity * GlTerrainPacker.STRIDE, GL15C.GL_STATIC_DRAW);
            GL15C.glBindBuffer(GL31C.GL_COPY_WRITE_BUFFER, 0);
            arena = new GlTerrainArena(capacity);
            ByteBuffer quads = MemoryUtil.memAlloc(MAX_QUADS_PER_DRAW * 6 * Short.BYTES);
            try {
                for (int quad = 0; quad < MAX_QUADS_PER_DRAW; quad++) {
                    int v = quad * 4;
                    quads.putShort((short) v).putShort((short) (v + 1)).putShort((short) (v + 2))
                            .putShort((short) (v + 2)).putShort((short) (v + 3)).putShort((short) v);
                }
                quads.flip();
                GlStateManager._glBindVertexArray(vao);
                GL15C.glBindBuffer(GL15C.GL_ELEMENT_ARRAY_BUFFER, indexBuffer);
                GL15C.glBufferData(GL15C.GL_ELEMENT_ARRAY_BUFFER, quads, GL15C.GL_STATIC_DRAW);
                VertexBuffer.unbind();
            } finally {
                MemoryUtil.memFree(quads);
            }
            commands = MemoryUtil.memAlloc(4096 * COMMAND_BYTES);
            instances = MemoryUtil.memAlloc(2048 * INSTANCE_BYTES);
            pointersDirty = true;
            initialized = true;
            Direct.LOGGER.info("Direct GL terrain ready ({})", GL11C.glGetString(GL11C.GL_VERSION));
            return true;
        } catch (RuntimeException exception) {
            fail("initialization failed", exception);
            return false;
        }
    }

    /** A draw failed: vanilla renders the terrain for the rest of the session. */
    public static void disable(Throwable cause) { fail("draw failed", cause); }

    private static void fail(String reason, Throwable cause) {
        failed = true;
        active = false;
        packing = false;
        generation++;
        if (cause == null) Direct.LOGGER.warn("Direct GL terrain disabled: {}", reason);
        else Direct.LOGGER.error("Direct GL terrain disabled: {}", reason, cause);
        // Vanilla's own buffers were always filled too, so it can take over without a rebuild.
    }

    private static volatile boolean reportedPackFailure;

    /** End of SectionCompiler.compile (meshing threads): attaches compact copies to the opaque layers. */
    public static void packLayers(java.util.Map<RenderType, com.mojang.blaze3d.vertex.MeshData> layers) {
        if (!packing) return;
        for (int layer = 0; layer < LAYERS; layer++) {
            RenderType type = layer == 0 ? RenderType.solid() : layer == 1 ? RenderType.cutoutMipped() : RenderType.cutout();
            com.mojang.blaze3d.vertex.MeshData mesh = layers.get(type);
            if (mesh == null) continue;
            var state = mesh.drawState();
            var format = state.format();
            if (format != com.mojang.blaze3d.vertex.DefaultVertexFormat.BLOCK
                    || state.mode() != com.mojang.blaze3d.vertex.VertexFormat.Mode.QUADS || mesh.indexBuffer() != null) continue;
            try {
                GlTerrainPacker.Packed packed = GlTerrainPacker.pack(mesh.vertexBuffer(), state.vertexCount(),
                        format.getVertexSize(), format.getOffset(com.mojang.blaze3d.vertex.VertexFormatElement.POSITION),
                        format.getOffset(com.mojang.blaze3d.vertex.VertexFormatElement.COLOR),
                        format.getOffset(com.mojang.blaze3d.vertex.VertexFormatElement.UV0),
                        format.getOffset(com.mojang.blaze3d.vertex.VertexFormatElement.UV2), layer);
                if (packed != null) ((GlTerrainHolders.Packed) (Object) mesh).direct$setGlPacked(packed);
            } catch (RuntimeException exception) {
                // This layer stays on vanilla rendering.
                if (!reportedPackFailure) {
                    reportedPackFailure = true;
                    Direct.LOGGER.error("Direct GL terrain could not pack a section layer", exception);
                }
            }
        }
    }

    /** HEAD of VertexBuffer.upload(MeshData): mirrors (or drops) this buffer's compact copy. */
    public static void upload(Object vertexBuffer, Object meshData) {
        var holder = (GlTerrainHolders.Buffer) vertexBuffer;
        releaseMesh(holder);
        if (!active || !(meshData instanceof GlTerrainHolders.Packed source)) return;
        GlTerrainPacker.Packed packed = source.direct$glPacked();
        if (packed == null) return;
        ByteBuffer data = packed.data();
        if (data == null) return;
        int base = allocate(packed.vertices);
        if (base < 0) return;
        GL15C.glBindBuffer(GL31C.GL_COPY_WRITE_BUFFER, arenaBuffer);
        GL15C.glBufferSubData(GL31C.GL_COPY_WRITE_BUFFER, (long) base * GlTerrainPacker.STRIDE, data);
        GL15C.glBindBuffer(GL31C.GL_COPY_WRITE_BUFFER, 0);
        holder.direct$setGlMesh(GlTerrainMesh.of(packed, base, generation));
        check("upload");
    }

    /** HEAD of VertexBuffer.close. */
    public static void releaseMesh(Object vertexBuffer) {
        var holder = (GlTerrainHolders.Buffer) vertexBuffer;
        if (!(holder.direct$glMesh() instanceof GlTerrainMesh mesh)) return;
        holder.direct$setGlMesh(null);
        if (mesh.generation == generation && arena != null) arena.release(mesh.base, mesh.vertices);
    }

    private static long allocations, allocationNanos, slowestAllocationNanos; // render thread, reset with the summary

    private static int allocate(int vertices) {
        long start = System.nanoTime();
        int base = arena.allocate(vertices);
        long spent = System.nanoTime() - start;
        allocations++;
        allocationNanos += spent;
        if (spent > slowestAllocationNanos) slowestAllocationNanos = spent;
        if (base >= 0) return base;
        long maxVertices = MAX_ARENA_BYTES / GlTerrainPacker.STRIDE;
        long next = Math.min(maxVertices, Math.max((long) arena.capacity() * 3 / 2, (long) arena.capacity() + vertices));
        if (next <= arena.capacity() || next - arena.capacity() < vertices && arena.capacity() + vertices > maxVertices) return -1;
        int replacement = GL15C.glGenBuffers();
        GL15C.glBindBuffer(GL31C.GL_COPY_WRITE_BUFFER, replacement);
        GL15C.glBufferData(GL31C.GL_COPY_WRITE_BUFFER, next * GlTerrainPacker.STRIDE, GL15C.GL_STATIC_DRAW);
        GL15C.glBindBuffer(GL31C.GL_COPY_READ_BUFFER, arenaBuffer);
        GL31C.glCopyBufferSubData(GL31C.GL_COPY_READ_BUFFER, GL31C.GL_COPY_WRITE_BUFFER, 0, 0,
                (long) arena.capacity() * GlTerrainPacker.STRIDE);
        GL15C.glBindBuffer(GL31C.GL_COPY_READ_BUFFER, 0);
        GL15C.glBindBuffer(GL31C.GL_COPY_WRITE_BUFFER, 0);
        GL15C.glDeleteBuffers(arenaBuffer);
        arenaBuffer = replacement;
        pointersDirty = true;
        arena.grow((int) next);
        Direct.LOGGER.info("Direct GL terrain arena grown to {} MiB", next * GlTerrainPacker.STRIDE >> 20);
        return arena.allocate(vertices);
    }

    /** Layer index for the three layers this path draws, or -1. */
    public static int layerIndex(RenderType type) {
        if (type == RenderType.solid()) return 0;
        if (type == RenderType.cutoutMipped()) return 1;
        if (type == RenderType.cutout()) return 2;
        return -1;
    }

    /** During a layer drawn by this path: vanilla must skip this section's buffer. */
    public static boolean drawn(VertexBuffer buffer) {
        return currentPass != 0 && ((GlTerrainHolders.Buffer) buffer).direct$glDrawnPass() == currentPass;
    }

    /**
     * Draws every visible section of the layer that has a compact copy; the render type's state is set up.
     * @return whether some visible section was left for vanilla (then vanilla's loop runs and skips the drawn ones)
     */
    public static boolean renderLayer(int layer, RenderType type, List<SectionRenderDispatcher.RenderSection> sections,
            double cameraX, double cameraY, double cameraZ, Matrix4f modelView, Matrix4f projection) {
        currentPass = ++pass == 0 ? ++pass : pass;
        currentModelView.set(modelView);
        currentProjection.set(projection);
        projection.mul(modelView, viewProjection).get(matrix);
        culling.update(matrix);
        commands.clear();
        instances.clear();
        int drawCount = 0, slots = 0;
        boolean leftovers = false;
        collectOpaqueSections(sections, cameraX, cameraY, cameraZ);
        int bit = 1 << layer;
        for (int k = 0; k < listCount; k++) {
            if ((listMasks[k] & bit) == 0) continue;
            SectionRenderDispatcher.RenderSection section = listSections[k];
            VertexBuffer buffer = ((GlTerrainHolders.Section) section).direct$glBuffers()[layer];
            var holder = (GlTerrainHolders.Buffer) buffer;
            if (!(holder.direct$glMesh() instanceof GlTerrainMesh mesh) || mesh.generation != generation) {
                leftovers = true;
                fallbackSections++;
                // Compiled before this path was on: rebuild it a few sections per frame (nearest first, as the list
                // is ordered), never all at once (allChanged freezes the game). Vanilla draws it meanwhile.
                if (adoptions < MAX_ADOPTIONS_PER_FRAME && holder.direct$glRequested() != generation && !section.isDirty()) {
                    // One rebuild gives every layer its copy: mark all three so the others do not ask again.
                    for (VertexBuffer other : ((GlTerrainHolders.Section) section).direct$glBuffers())
                        ((GlTerrainHolders.Buffer) other).direct$setGlRequested(generation);
                    section.setDirty(false);
                    adoptions++;
                }
                continue;
            }
            holder.direct$setGlDrawnPass(currentPass);
            drawnSections++;
            BlockPos origin = section.getOrigin();
            float ox = (float) (origin.getX() - cameraX), oy = (float) (origin.getY() - cameraY), oz = (float) (origin.getZ() - cameraZ);
            int before = drawCount;
            EMITTER.mesh = mesh;
            EMITTER.slot = slots;
            EMITTER.drawCount = drawCount;
            GlTerrainCulling.runs(mesh, NO_CULL ? GlTerrainCulling.ALL : culling.mask(mesh, ox, oy, oz), EMITTER);
            drawCount = EMITTER.drawCount;
            if (drawCount != before) {
                instances = reserve(instances, INSTANCE_BYTES);
                instances.putFloat(ox).putFloat(oy).putFloat(oz);
                slots++;
            }
        }
        draws += drawCount;
        if (drawCount > 0) {
            boolean profile = com.redondoguibi.direct.GpuStageProfiler.ENABLED;
            if (profile) com.redondoguibi.direct.GpuStageProfiler.push("glterrain" + layer);
            draw(layer, drawCount);
            if (profile) com.redondoguibi.direct.GpuStageProfiler.pop();
        }
        return leftovers;
    }

    // This frame's visible sections that have an opaque layer, in vanilla order (near first: sorting them exactly by
    // distance measured no faster, 326 against 331 FPS).
    private static SectionRenderDispatcher.RenderSection[] listSections = new SectionRenderDispatcher.RenderSection[1024];
    private static byte[] listMasks = new byte[1024];
    private static int listCount, listSize = -1;
    private static long listFrame = -1;
    private static Object listSource;

    /**
     * One pass over vanilla's visible list per frame for all three layers. Most visible sections are air: they are
     * dropped by hasNoRenderableLayers, and the rest by a layer mask cached on their CompiledSection, so the layers
     * neither walk the whole list nor look up the layer set per section (that lookup was 26% of the render thread).
     */
    private static void collectOpaqueSections(List<SectionRenderDispatcher.RenderSection> sections,
            double cameraX, double cameraY, double cameraZ) {
        if (listFrame == frameCounter && listSource == sections && listSize == sections.size()) return;
        listFrame = frameCounter;
        listSource = sections;
        listSize = sections.size();
        listCount = 0;
        // Sodium's fog occlusion: the fog is set up once before the terrain, so one read serves the three layers.
        double fog = FogOcclusion.glTerrainLimit();
        boolean sphere = FogOcclusion.glTerrainSphere();
        boolean fogCulling = !Double.isNaN(fog);
        for (int i = 0, n = sections.size(); i < n; i++) {
            SectionRenderDispatcher.RenderSection section = sections.get(i);
            SectionRenderDispatcher.CompiledSection compiled = section.getCompiled();
            if (compiled.hasNoRenderableLayers()) continue;
            int mask = ((GlTerrainHolders.Compiled) compiled).direct$glLayerMask() & 7;
            if (mask == 0) continue;
            if (fogCulling && FogOcclusion.hidesGl(section.getOrigin(), cameraX, cameraY, cameraZ, fog, sphere)) continue;
            if (listCount == listSections.length) {
                listSections = java.util.Arrays.copyOf(listSections, listCount * 2);
                listMasks = java.util.Arrays.copyOf(listMasks, listCount * 2);
            }
            listSections[listCount] = section;
            listMasks[listCount++] = (byte) mask;
        }
        // Do not keep sections alive past their frame.
        java.util.Arrays.fill(listSections, listCount, Math.min(listSections.length, listCount + 64), null);
    }

    private static final Emitter EMITTER = new Emitter();

    /** One indirect command per run (split at the shared index buffer's 16384 quads); baseInstance = section slot. */
    private static final class Emitter implements GlTerrainCulling.RunSink {
        GlTerrainMesh mesh;
        int slot, drawCount;

        @Override public void run(int firstQuad, int quads) {
            while (quads > 0) {
                int part = Math.min(quads, MAX_QUADS_PER_DRAW);
                commands = reserve(commands, COMMAND_BYTES);
                commands.putInt(part * 6).putInt(1).putInt(0).putInt(mesh.base + firstQuad * 4).putInt(slot);
                drawCount++;
                firstQuad += part;
                quads -= part;
            }
        }
    }

    private static ByteBuffer reserve(ByteBuffer buffer, int bytes) {
        if (buffer.remaining() >= bytes) return buffer;
        int position = buffer.position();
        ByteBuffer larger = MemoryUtil.memRealloc(buffer, Math.max(buffer.capacity() * 2, position + bytes));
        larger.limit(larger.capacity()).position(position);
        return larger;
    }

    private static final boolean DEBUG = Boolean.getBoolean("direct.glTerrainDebug");
    /**
     * How a layer's draws are issued. multidraw (default): one glMultiDrawElementsBaseVertex, the section offset read
     * per draw through gl_DrawID. loop: one glDrawElementsInstancedBaseVertexBaseInstance per draw. indirect: one
     * glMultiDrawElementsIndirect; measured slowest on Intel UHD 630, where indirect commands stall the GPU's command
     * streamer (opaque terrain 1.75 ms of GPU against 1.43 ms for the same draws issued directly).
     */
    private static final String DRAW_MODE = System.getProperty("direct.glTerrainDraw", "multidraw");
    private static boolean multiDraw;
    // Diagnostics: draw every face group.
    private static final boolean NO_CULL = Boolean.getBoolean("direct.glTerrainNoCull");
    private static int debugReports;

    private static void check(String where) {
        if (!DEBUG) return;
        int error = GL11C.glGetError();
        if (error != GL11C.GL_NO_ERROR && debugReports++ < 40) Direct.LOGGER.warn("Direct GL terrain GL error 0x{} at {}", Integer.toHexString(error), where);
    }

    private static void draw(int layer, int drawCount) {
        check("before draw");
        ShaderInstance vanilla = RenderSystem.getShader();
        int program = programs[layer + (multiDraw ? LAYERS : 0)];
        int[] at = locations[layer + (multiDraw ? LAYERS : 0)];
        try {
            GlStateManager._glUseProgram(program);
            check("use program");
            try (MemoryStack stack = MemoryStack.stackPush()) {
                var floats = stack.mallocFloat(16);
                // modelView and projection were folded into `matrix` only for culling; upload them separately.
                GL20C.glUniformMatrix4fv(at[0], false, currentModelView.get(floats));
                GL20C.glUniformMatrix4fv(at[1], false, currentProjection.get(floats));
            }
            GL20C.glUniform1i(at[2], RenderSystem.getShaderFogShape().getIndex());
            float[] color = RenderSystem.getShaderColor();
            GL20C.glUniform4f(at[3], color[0], color[1], color[2], color[3]);
            GL20C.glUniform1f(at[4], RenderSystem.getShaderFogStart());
            GL20C.glUniform1f(at[5], RenderSystem.getShaderFogEnd());
            float[] fog = RenderSystem.getShaderFogColor();
            GL20C.glUniform4f(at[6], fog[0], fog[1], fog[2], fog[3]);
            check("uniforms");
            RenderSystem.activeTexture(GL20C.GL_TEXTURE0);
            RenderSystem.bindTexture(RenderSystem.getShaderTexture(0));
            RenderSystem.activeTexture(GL20C.GL_TEXTURE1);
            RenderSystem.bindTexture(RenderSystem.getShaderTexture(2));
            RenderSystem.activeTexture(GL20C.GL_TEXTURE0);
            check("textures");
            GlStateManager._glBindVertexArray(vao);
            if (pointersDirty) bindPointers();
            check("vao");
            instances.flip();
            if (!multiDraw) {
                GL15C.glBindBuffer(GL15C.GL_ARRAY_BUFFER, instanceBuffer);
                GL15C.glBufferData(GL15C.GL_ARRAY_BUFFER, instances, GL15C.GL_STREAM_DRAW);
                GL15C.glBindBuffer(GL15C.GL_ARRAY_BUFFER, 0);
            }
            commands.flip();
            if (multiDraw) {
                multiDraw(drawCount);
            } else if (!"indirect".equals(DRAW_MODE)) {
                for (int i = 0; i < drawCount; i++) {
                    org.lwjgl.opengl.GL42C.glDrawElementsInstancedBaseVertexBaseInstance(GL11C.GL_TRIANGLES,
                            commands.getInt(i * 20), GL11C.GL_UNSIGNED_SHORT, 0L, 1, commands.getInt(i * 20 + 12),
                            commands.getInt(i * 20 + 16));
                }
            } else {
                long offset = indirectOffset(commands.remaining());
                GL15C.glBindBuffer(GL40C.GL_DRAW_INDIRECT_BUFFER, indirectBuffer);
                GL15C.glBufferSubData(GL40C.GL_DRAW_INDIRECT_BUFFER, offset, commands);
                check("buffers");
                GL43C.glMultiDrawElementsIndirect(GL11C.GL_TRIANGLES, GL11C.GL_UNSIGNED_SHORT, offset, drawCount, 0);
                GL15C.glBindBuffer(GL40C.GL_DRAW_INDIRECT_BUFFER, 0);
            }
            check("multi-draw");
        } finally {
            VertexBuffer.unbind();
            // Resets ShaderInstance's program cache (and its sampler bindings) so vanilla rebinds everything.
            if (vanilla != null) vanilla.clear();
            else GlStateManager._glUseProgram(0);
            check("cleanup");
        }
    }

    private static java.nio.IntBuffer drawCounts, drawBases;
    private static org.lwjgl.PointerBuffer drawIndices;
    private static ByteBuffer drawOffsets;
    private static int offsetBuffer, offsetAlignment = 256;
    private static long offsetCapacity, offsetCursor;

    /** One glMultiDrawElementsBaseVertex; each draw's section offset comes from a storage buffer by gl_DrawID. */
    private static void multiDraw(int drawCount) {
        if (drawCounts == null || drawCounts.capacity() < drawCount) {
            int capacity = Math.max(4096, Integer.highestOneBit(drawCount) << 1);
            if (drawCounts != null) {
                MemoryUtil.memFree(drawCounts);
                MemoryUtil.memFree(drawBases);
                MemoryUtil.memFree(drawIndices);
                MemoryUtil.memFree(drawOffsets);
            }
            drawCounts = MemoryUtil.memAllocInt(capacity);
            drawBases = MemoryUtil.memAllocInt(capacity);
            drawIndices = MemoryUtil.memCallocPointer(capacity); // every draw starts at index 0 of the shared buffer
            drawOffsets = MemoryUtil.memAlloc(capacity * 16);
        }
        drawCounts.clear();
        drawBases.clear();
        drawOffsets.clear();
        for (int i = 0; i < drawCount; i++) {
            drawCounts.put(commands.getInt(i * COMMAND_BYTES));
            drawBases.put(commands.getInt(i * COMMAND_BYTES + 12));
            int slot = commands.getInt(i * COMMAND_BYTES + 16) * INSTANCE_BYTES;
            drawOffsets.putFloat(instances.getFloat(slot)).putFloat(instances.getFloat(slot + 4))
                    .putFloat(instances.getFloat(slot + 8)).putFloat(0);
        }
        drawCounts.flip();
        drawBases.flip();
        drawOffsets.flip();
        drawIndices.position(0).limit(drawCount);
        int bytes = drawOffsets.remaining();
        // Same rule as the indirect ring: storage is created once and only written with glBufferSubData.
        if (bytes > offsetCapacity) {
            if (offsetBuffer != 0) GL15C.glDeleteBuffers(offsetBuffer);
            offsetCapacity = Math.max(1L << 20, Long.highestOneBit(bytes) << 2);
            offsetBuffer = GL15C.glGenBuffers();
            GL15C.glBindBuffer(GL43C.GL_SHADER_STORAGE_BUFFER, offsetBuffer);
            GL15C.glBufferData(GL43C.GL_SHADER_STORAGE_BUFFER, offsetCapacity, GL15C.GL_DYNAMIC_DRAW);
            offsetCursor = 0;
        }
        if (offsetCursor + bytes > offsetCapacity) offsetCursor = 0;
        long offset = offsetCursor;
        offsetCursor += (bytes + offsetAlignment - 1) / offsetAlignment * (long) offsetAlignment;
        GL15C.glBindBuffer(GL43C.GL_SHADER_STORAGE_BUFFER, offsetBuffer);
        GL15C.glBufferSubData(GL43C.GL_SHADER_STORAGE_BUFFER, offset, drawOffsets);
        GL15C.glBindBuffer(GL43C.GL_SHADER_STORAGE_BUFFER, 0);
        GL30C.glBindBufferRange(GL43C.GL_SHADER_STORAGE_BUFFER, 0, offsetBuffer, offset, bytes);
        check("offsets");
        org.lwjgl.opengl.GL32C.glMultiDrawElementsBaseVertex(GL11C.GL_TRIANGLES, drawCounts, GL11C.GL_UNSIGNED_SHORT,
                drawIndices, drawBases);
        GL30C.glBindBufferBase(GL43C.GL_SHADER_STORAGE_BUFFER, 0, 0);
    }

    private static final Matrix4f currentModelView = new Matrix4f(), currentProjection = new Matrix4f();
    private static long indirectCapacity, indirectCursor;

    /**
     * Where this layer's commands go in the indirect ring. The buffer's storage is created once and only ever written
     * with glBufferSubData: on Intel's driver (UHD 630, 31.0.101.2140), after an indirect buffer that was drawn from is
     * re-specified with glBufferData, every later glMultiDrawElementsIndirect from it fails with GL_INVALID_OPERATION
     * (reproduced by GlTerrainRenderTest). A layer larger than the ring gets a new, larger buffer object.
     */
    private static long indirectOffset(int bytes) {
        if (bytes > indirectCapacity) {
            if (indirectBuffer != 0) GL15C.glDeleteBuffers(indirectBuffer);
            indirectCapacity = Math.max(1L << 20, Long.highestOneBit(bytes) << 2);
            indirectBuffer = GL15C.glGenBuffers();
            GL15C.glBindBuffer(GL40C.GL_DRAW_INDIRECT_BUFFER, indirectBuffer);
            GL15C.glBufferData(GL40C.GL_DRAW_INDIRECT_BUFFER, indirectCapacity, GL15C.GL_DYNAMIC_DRAW);
            GL15C.glBindBuffer(GL40C.GL_DRAW_INDIRECT_BUFFER, 0);
            indirectCursor = 0;
        }
        if (indirectCursor + bytes > indirectCapacity) indirectCursor = 0;
        long offset = indirectCursor;
        indirectCursor += (bytes + 63) & ~63L;
        return offset;
    }

    /** End of a layer drawn by this path. */
    public static void endLayer() { currentPass = 0; }

    private static void bindPointers() {
        GL15C.glBindBuffer(GL15C.GL_ARRAY_BUFFER, arenaBuffer);
        int stride = GlTerrainPacker.STRIDE;
        GL20C.glEnableVertexAttribArray(0);
        GL20C.glVertexAttribPointer(0, 3, GL11C.GL_UNSIGNED_SHORT, false, stride, 0L);
        GL20C.glEnableVertexAttribArray(1);
        GL30C.glVertexAttribIPointer(1, 1, GL11C.GL_UNSIGNED_SHORT, stride, 6L);
        GL20C.glEnableVertexAttribArray(2);
        GL20C.glVertexAttribPointer(2, 4, GL11C.GL_UNSIGNED_BYTE, true, stride, 8L);
        GL20C.glEnableVertexAttribArray(3);
        GL20C.glVertexAttribPointer(3, 2, GL11C.GL_FLOAT, false, stride, 12L);
        GL15C.glBindBuffer(GL15C.GL_ARRAY_BUFFER, instanceBuffer);
        GL20C.glEnableVertexAttribArray(4);
        GL20C.glVertexAttribPointer(4, 3, GL11C.GL_FLOAT, false, INSTANCE_BYTES, 0L);
        GL33C.glVertexAttribDivisor(4, 1);
        GL15C.glBindBuffer(GL15C.GL_ARRAY_BUFFER, 0);
        pointersDirty = false;
    }

    /** The vertex shader for multidraw: ChunkOffset per draw from a storage buffer, by gl_DrawID. */
    static String drawIdVertexSource() {
        String source = VERTEX.replace("#version 330 core", "#version 460 core")
                .replace("layout(location = 4) in vec3 ChunkOffset;",
                        "layout(std430, binding = 0) readonly buffer DirectChunkOffsets {\n    vec4 chunkOffsets[];\n};")
                .replace("void main() {\n", "void main() {\n    vec3 ChunkOffset = chunkOffsets[gl_DrawID].xyz;\n");
        if (!source.contains("gl_DrawID") || source.contains("in vec3 ChunkOffset")) throw new IllegalStateException("gl_DrawID source");
        return source;
    }

    private static int createProgram(int layer, boolean drawId) {
        int slot = layer + (drawId ? LAYERS : 0);
        int vertex = compile(GL20C.GL_VERTEX_SHADER, drawId ? drawIdVertexSource() : VERTEX);
        int fragment = compile(GL20C.GL_FRAGMENT_SHADER, fragmentSource(layer));
        int program = GL20C.glCreateProgram();
        GL20C.glAttachShader(program, vertex);
        GL20C.glAttachShader(program, fragment);
        GL20C.glLinkProgram(program);
        GL20C.glDetachShader(program, vertex);
        GL20C.glDetachShader(program, fragment);
        GL20C.glDeleteShader(vertex);
        GL20C.glDeleteShader(fragment);
        if (GL20C.glGetProgrami(program, GL20C.GL_LINK_STATUS) == GL11C.GL_FALSE) {
            String log = GL20C.glGetProgramInfoLog(program);
            GL20C.glDeleteProgram(program);
            throw new IllegalStateException("link: " + log);
        }
        String[] names = {"ModelViewMat", "ProjMat", "FogShape", "ColorModulator", "FogStart", "FogEnd", "FogColor"};
        for (int i = 0; i < names.length; i++) locations[slot][i] = GL20C.glGetUniformLocation(program, names[i]);
        // Without binding the program: ShaderInstance caches the bound program and would not notice a change.
        org.lwjgl.opengl.GL41C.glProgramUniform1i(program, GL20C.glGetUniformLocation(program, "Sampler0"), 0);
        org.lwjgl.opengl.GL41C.glProgramUniform1i(program, GL20C.glGetUniformLocation(program, "Sampler2"), 1);
        return program;
    }

    /** Fragment shader of a layer: rendertype_solid, rendertype_cutout_mipped (alpha 0.5) or rendertype_cutout (0.1). */
    static String fragmentSource(int layer) {
        String cutoff = layer == 0 ? "" : "if (color.a < " + (layer == 1 ? "0.5" : "0.1") + ") {\n        discard;\n    }";
        return FRAGMENT.replace("CUTOFF_CHECK", cutoff);
    }

    private static int compile(int type, String source) {
        int shader = GL20C.glCreateShader(type);
        GL20C.glShaderSource(shader, source);
        GL20C.glCompileShader(shader);
        if (GL20C.glGetShaderi(shader, GL20C.GL_COMPILE_STATUS) == GL11C.GL_FALSE) {
            String log = GL20C.glGetShaderInfoLog(shader);
            GL20C.glDeleteShader(shader);
            throw new IllegalStateException("compile: " + log);
        }
        return shader;
    }

    /** One line of counters for the diagnostics screen and the periodic log. */
    public static String summary() {
        if (!initialized) return failed ? "failed" : "off";
        return String.format(java.util.Locale.ROOT, "%s, arena %d/%d MiB, %d free ranges (largest %d MiB), per frame %.0f sections, %.0f draws, %.1f vanilla",
                active ? "active" : "inactive", arena.used() * GlTerrainPacker.STRIDE >> 20,
                (long) arena.capacity() * GlTerrainPacker.STRIDE >> 20, arena.freeRanges(),
                (long) arena.largestFreeRange() * GlTerrainPacker.STRIDE >> 20,
                frames == 0 ? 0.0 : (double) drawnSections / frames, frames == 0 ? 0.0 : (double) draws / frames,
                frames == 0 ? 0.0 : (double) fallbackSections / frames);
    }

    // Vanilla rendertype_solid/cutout/cutout_mipped (1.21.1) with fog.glsl and light.glsl inlined; only the inputs
    // differ: the compact position is decoded exactly and ChunkOffset arrives per draw.
    static final String VERTEX = """
            #version 330 core

            layout(location = 0) in vec3 PackedPosition;
            layout(location = 1) in uint PackedLight;
            layout(location = 2) in vec4 Color;
            layout(location = 3) in vec2 UV0;
            layout(location = 4) in vec3 ChunkOffset;

            uniform sampler2D Sampler2;

            uniform mat4 ModelViewMat;
            uniform mat4 ProjMat;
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
                vec3 Position = PackedPosition * (1.0 / 2048.0) - 8.0;
                ivec2 UV2 = ivec2(int(PackedLight & 255u), int(PackedLight >> 8u));
                vec3 pos = Position + ChunkOffset;
                gl_Position = ProjMat * ModelViewMat * vec4(pos, 1.0);

                vertexDistance = fog_distance(pos, FogShape);
                vertexColor = Color * minecraft_sample_lightmap(Sampler2, UV2);
                texCoord0 = UV0;
            }
            """;

    static final String FRAGMENT = """
            #version 330 core

            uniform sampler2D Sampler0;

            uniform vec4 ColorModulator;
            uniform float FogStart;
            uniform float FogEnd;
            uniform vec4 FogColor;

            in float vertexDistance;
            in vec4 vertexColor;
            in vec2 texCoord0;

            out vec4 fragColor;

            vec4 linear_fog(vec4 inColor, float vertexDistance, float fogStart, float fogEnd, vec4 fogColor) {
                if (vertexDistance <= fogStart) {
                    return inColor;
                }

                float fogValue = vertexDistance < fogEnd ? smoothstep(fogStart, fogEnd, vertexDistance) : 1.0;
                return vec4(mix(inColor.rgb, fogColor.rgb, fogValue * fogColor.a), inColor.a);
            }

            void main() {
                vec4 color = texture(Sampler0, texCoord0) * vertexColor * ColorModulator;
                CUTOFF_CHECK
                fragColor = linear_fog(color, vertexDistance, FogStart, FogEnd, FogColor);
            }
            """;
}
