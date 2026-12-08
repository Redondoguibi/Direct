package com.redondoguibi.direct.optimization;

import java.lang.reflect.Field;
import java.util.ArrayDeque;
import java.util.List;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.redondoguibi.direct.Direct;

import it.unimi.dsi.fastutil.objects.Reference2IntOpenHashMap;
import it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderStateShard;
import net.minecraft.client.renderer.RenderType;

/**
 * Iris's batched entity rendering, reimplemented for the level's main buffer source (experimental, feature
 * {@code iris.batched_entities}, off by default).
 *
 * <p>Vanilla gives every render type that has no fixed buffer (entity textures, text, shadows) one shared buffer:
 * asking for another type draws the previous one. In a scene with many mobs or block entities, models of different
 * textures alternate, and nearly every model becomes its own draw (in the DX12 backend, its own mirrored draw).
 * Here, while the entities and block entities are drawn, each batchable type gets a buffer of its own, and the
 * buffers are drawn together before anything else is drawn: opaque types first, then decals (equal depth or depth
 * offset), then translucent ones, each class in the order {@link BatchOrder} derives from how the models used them.
 *
 * <p>What keeps the image: opaque geometry with depth writes gives the same result in any order, overlays keep their
 * order after the base they cover, and a translucent draw now always lands over every opaque model instead of only
 * over the ones drawn before it (vanilla's order there is the entity list's, not depth). Render types that cannot be
 * classified (other implementations, strips and fans, other output targets) are barriers: everything batched before
 * is drawn first, exactly as vanilla would. Any explicit {@code endBatch}/{@code endLastBatch} also draws everything
 * first. Render thread only.
 */
public final class EntityBatching {
    static final int OPAQUE = 0, DECAL = 1, TRANSLUCENT = 2, NOT_BATCHED = -1;
    /** More distinct types than this in one window: draw what is pending and start again (bounds native memory). */
    private static final int MAX_PENDING_TYPES = 64;
    private static final int INITIAL_BUFFER_BYTES = 64 << 10;
    private static final boolean DEBUG = Boolean.getBoolean("direct.batchingDebug");

    private static MultiBufferSource.BufferSource source;
    private static boolean flushing, broken;
    private static final Reference2ObjectOpenHashMap<RenderType, Batch> pending = new Reference2ObjectOpenHashMap<>();
    private static final BatchOrder<RenderType> order = new BatchOrder<>();
    private static final ArrayDeque<ByteBufferBuilder> pool = new ArrayDeque<>();
    private static final Reference2IntOpenHashMap<RenderType> classes = new Reference2IntOpenHashMap<>();
    private static long windowDraws, windowUses, windows, barriers, lastReport = System.nanoTime();

    private record Batch(ByteBufferBuilder bytes, BufferBuilder builder) {}

    private EntityBatching() {}

    private static boolean featureEnabled() {
        var settings = OptimizationMixinPlugin.settings();
        return settings != null && settings.enabled(OptimizationSettings.Feature.BATCHED_ENTITIES);
    }

    /** Entity and block-entity pass of renderLevel: batch the main buffer source until {@link #endWindow()}. */
    public static void beginWindow(MultiBufferSource.BufferSource main) {
        endWindow();
        if (broken || !featureEnabled()) return;
        source = main;
        windows++;
    }

    public static void endWindow() {
        if (source == null) return;
        flush();
        source = null;
        report();
    }

    /** Whether this buffer source's calls are being batched now. */
    public static boolean owns(Object bufferSource) {
        return source == bufferSource && !flushing;
    }

    public static void startGroup() { if (source != null) order.startGroup(); }

    public static void endGroup() { if (source != null) order.endGroup(); }

    /** Draw class of a render type, or {@link #NOT_BATCHED}; cached per render type instance. */
    static int classify(RenderType type) {
        int known = classes.getOrDefault(type, Integer.MIN_VALUE);
        if (known != Integer.MIN_VALUE) return known;
        int computed = compute(type);
        // Some mods create render types per frame: never let this cache grow without bound.
        if (classes.size() > 4096) classes.clear();
        classes.put(type, computed);
        return computed;
    }

    /** Whether requests of this type are batched (otherwise they are barriers handled by vanilla). */
    public static boolean batchable(RenderType type) {
        return classify(type) != NOT_BATCHED;
    }

    /**
     * Batches one request. Returns the type's own buffer, or {@code null} when the type is a barrier: then everything
     * pending has just been drawn and vanilla handles the request.
     */
    public static VertexConsumer buffer(RenderType type) {
        int drawClass = classify(type);
        if (drawClass == NOT_BATCHED) {
            if (!pending.isEmpty()) barriers++;
            flush();
            return null;
        }
        windowUses++;
        Batch batch = pending.get(type);
        if (batch == null) {
            if (pending.size() >= MAX_PENDING_TYPES) flush();
            ByteBufferBuilder bytes = pool.isEmpty() ? new ByteBufferBuilder(INITIAL_BUFFER_BYTES) : pool.pop();
            batch = new Batch(bytes, new BufferBuilder(bytes, type.mode(), type.format()));
            pending.put(type, batch);
        }
        order.use(type, drawClass);
        return batch.builder();
    }

    /** Draws everything batched so far, class by class in {@link BatchOrder} order. */
    public static void flush() {
        if (flushing || pending.isEmpty()) {
            if (!flushing) order.reset();
            return;
        }
        flushing = true;
        List<RenderType> sequence = order.order();
        try {
            for (RenderType type : sequence) {
                Batch batch = pending.remove(type);
                if (batch == null) continue;
                MeshData mesh = batch.builder().build();
                if (mesh != null) {
                    if (type.sortOnUpload()) mesh.sortQuads(batch.bytes(), RenderSystem.getVertexSorting());
                    type.draw(mesh);
                    windowDraws++;
                }
                release(batch.bytes());
            }
        } catch (RuntimeException exception) {
            // Never leave the game without entities: vanilla takes over for the rest of the session.
            broken = true;
            source = null;
            Direct.LOGGER.error("Direct batched entity rendering disabled after a draw failed", exception);
            throw exception;
        } finally {
            for (Batch leftover : pending.values()) {
                // Only after a failure: drop their vertices.
                leftover.bytes().discard();
                release(leftover.bytes());
            }
            pending.clear();
            order.reset();
            flushing = false;
        }
    }

    private static void release(ByteBufferBuilder bytes) {
        if (pool.size() < MAX_PENDING_TYPES) pool.push(bytes);
        else bytes.close();
    }

    private static void report() {
        if (!DEBUG || System.nanoTime() - lastReport < 20_000_000_000L) return;
        lastReport = System.nanoTime();
        Direct.LOGGER.info("Direct batched entities: {} draws for {} batched buffer requests in {} windows ({} barriers) in 20 s",
                windowDraws, windowUses, windows, barriers);
        windowDraws = windowUses = windows = barriers = 0;
    }

    // ---- Classification from the render type's composite state (read once per type) ----

    private static boolean reflectionReady, reflectionFailed;
    private static Class<?> compositeType;
    private static Field state, transparency, depthTest, writeMask, layering, output;
    private static Object noTransparency, equalDepth, lequalDepth, colorDepthWrite, noLayering, mainTarget, itemEntityTarget;

    private static int compute(RenderType type) {
        if (!type.canConsolidateConsecutiveGeometry()) return NOT_BATCHED;
        if (!reflection() || !compositeType.isInstance(type)) return NOT_BATCHED;
        try {
            Object composite = state.get(type);
            Object out = output.get(composite);
            if (out != mainTarget && out != itemEntityTarget) return NOT_BATCHED;
            Object blend = transparency.get(composite), depth = depthTest.get(composite), mask = writeMask.get(composite),
                    layer = layering.get(composite);
            return classOf(blend == noTransparency, depth == equalDepth, depth == lequalDepth, mask == colorDepthWrite,
                    layer == noLayering);
        } catch (ReflectiveOperationException | RuntimeException exception) {
            return NOT_BATCHED;
        }
    }

    /**
     * Pure rule. Opaque: no blending, depth test {@code <=}, colour and depth writes, no layering. Decal: no blending
     * with an equal-depth test or a depth offset (drawn over geometry already in place). Everything else that blends,
     * or skips the depth write or test, is translucent and comes last.
     */
    static int classOf(boolean noBlend, boolean equalDepthTest, boolean lequalDepthTest, boolean colorDepthWrite,
            boolean noLayering) {
        if (noBlend && colorDepthWrite) {
            if (equalDepthTest || (lequalDepthTest && !noLayering)) return DECAL;
            if (lequalDepthTest) return OPAQUE;
        }
        return TRANSLUCENT;
    }

    private static boolean reflection() {
        if (reflectionReady) return true;
        if (reflectionFailed) return false;
        try {
            compositeType = Class.forName("net.minecraft.client.renderer.RenderType$CompositeRenderType");
            state = accessible(compositeType.getDeclaredField("state"));
            Class<?> compositeState = Class.forName("net.minecraft.client.renderer.RenderType$CompositeState");
            transparency = accessible(compositeState.getDeclaredField("transparencyState"));
            depthTest = accessible(compositeState.getDeclaredField("depthTestState"));
            writeMask = accessible(compositeState.getDeclaredField("writeMaskState"));
            layering = accessible(compositeState.getDeclaredField("layeringState"));
            output = accessible(compositeState.getDeclaredField("outputState"));
            noTransparency = shard("NO_TRANSPARENCY");
            equalDepth = shard("EQUAL_DEPTH_TEST");
            lequalDepth = shard("LEQUAL_DEPTH_TEST");
            colorDepthWrite = shard("COLOR_DEPTH_WRITE");
            noLayering = shard("NO_LAYERING");
            mainTarget = shard("MAIN_TARGET");
            itemEntityTarget = shard("ITEM_ENTITY_TARGET");
            reflectionReady = true;
            return true;
        } catch (ReflectiveOperationException | RuntimeException exception) {
            reflectionFailed = true;
            Direct.LOGGER.warn("Direct batched entity rendering unavailable: render type states cannot be read", exception);
            return false;
        }
    }

    private static Field accessible(Field field) {
        field.setAccessible(true);
        return field;
    }

    private static Object shard(String name) throws ReflectiveOperationException {
        return accessible(RenderStateShard.class.getDeclaredField(name)).get(null);
    }
}
