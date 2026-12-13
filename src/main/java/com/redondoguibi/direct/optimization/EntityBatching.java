package com.redondoguibi.direct.optimization;

import java.lang.reflect.Field;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.joml.Matrix4f;
import org.lwjgl.system.MemoryUtil;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.blaze3d.vertex.VertexFormatElement;
import com.redondoguibi.direct.Direct;
import com.redondoguibi.direct.optimization.mixin.BufferBuilderVerticesAccessor;

import it.unimi.dsi.fastutil.objects.Reference2IntOpenHashMap;
import it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap;
import net.minecraft.client.Minecraft;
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
 *
 * <p>Name tags: types drawn without the depth test (the see-through part of a name tag: faint letters and the 25%
 * black background) depend on order, since vanilla draws them right after their entity and the entities drawn later
 * paint over them. When a window has any, it is drawn in layers ({@link SeeThroughOrder}): every request remembers
 * which entity wrote which vertices, those get a screen rectangle (every vertex projected as the shaders do), and each
 * tag keeps vanilla's order against what it overlaps; vertices of one type that land in different layers are copied
 * apart (the largest layer stays in place, the copied vertices become empty triangles there). What an entity draws
 * after its tag's text (its shadow, a minecart's body) is a unit of its own. A tag may ignore its own entity when they
 * overlap by a thin band ({@code -Ddirect.batchingTagSlack}, a fraction of the tag's height, 0.5 by default; 0 is
 * exact): otherwise rows of named mobs seen from above chain every row into a layer of its own.
 * {@code -Ddirect.batchingTagOrder=false} goes back to drawing the tags after every entity.
 */
public final class EntityBatching {
    static final int OPAQUE = 0, DECAL = 1, TRANSLUCENT = 2, SEE_THROUGH = 3, NOT_BATCHED = -1;
    /** More distinct types than this in one window: draw what is pending and start again (bounds native memory). */
    private static final int MAX_PENDING_TYPES = 64;
    private static final int INITIAL_BUFFER_BYTES = 64 << 10;
    private static final boolean DEBUG = Boolean.getBoolean("direct.batchingDebug");
    private static final boolean TAG_ORDER = !"false".equalsIgnoreCase(System.getProperty("direct.batchingTagOrder"));
    private static final float TAG_SLACK = slack(System.getProperty("direct.batchingTagSlack"));
    private static final int ROLE_UNIT = 0, ROLE_SEE_THROUGH = 1, ROLE_AFTER = 2;
    private static final int PHASE_NONE = 0, PHASE_START = 1, PHASE_UNIT = 2, PHASE_TAG = 3, PHASE_AFTER = 4;

    private static MultiBufferSource.BufferSource source;
    private static boolean flushing, broken;
    private static final Reference2ObjectOpenHashMap<RenderType, Batch> pending = new Reference2ObjectOpenHashMap<>();
    private static final BatchOrder<RenderType> order = new BatchOrder<>();
    private static final ArrayDeque<ByteBufferBuilder> pool = new ArrayDeque<>();
    private static final Reference2IntOpenHashMap<RenderType> classes = new Reference2IntOpenHashMap<>();
    private static long windowDraws, windowUses, windows, barriers, lastReport = System.nanoTime();
    private static long layeredWindows, layers, copiedVertices, emptiedVertices;

    // Who wrote which vertices: one record per request (merged while the same entity keeps writing the same type).
    private static final SeeThroughOrder tags = new SeeThroughOrder();
    private static Batch[] recordBatch = new Batch[256];
    private static int[] recordStart = new int[256], recordEnd = new int[256], recordItem = new int[256], recordRole = new int[256];
    private static int records;
    private static Batch current;
    private static int currentItem, currentRole;
    private static boolean anyTag, grouped;
    private static int phase, groupKey, unitItem = -1, tagItem = -1;

    /** A see-through draw: consecutive requests of one type in a see-through slot, copied together. */
    private record Chunk(Batch batch, MeshData mesh, ByteBufferBuilder bytes) {}

    /** Screen rectangles (normalized device coordinates: minX, minY, maxX, maxY) of each item and its after-part. */
    private static float[] box = new float[64 * 4], afterBox = new float[64 * 4];

    static {
        tags.setOwnSlack(TAG_SLACK);
    }

    static float slack(String value) {
        if (value == null) return 0.5f;
        try {
            float parsed = Float.parseFloat(value.trim());
            return parsed >= 0f && parsed <= 1f ? parsed : 0.5f;
        } catch (NumberFormatException exception) {
            return 0.5f;
        }
    }

    private static final class Batch {
        final RenderType type;
        final int drawClass;
        final ByteBufferBuilder bytes;
        final BufferBuilder builder;
        /** Text vertex formats (a tag's own letters); lines, which their shader widens on screen. */
        final boolean text, lines;
        /** Vertices already attributed to a request, and the last request's item and role. */
        int recorded, lastItem = -1, lastRole;
        MeshData mesh;
        /** Layered windows: the mesh each slot draws (the in-place one or a copy) and the copies' buffers. */
        MeshData[] slotMesh;
        ByteBufferBuilder[] slotBytes;

        Batch(RenderType type, int drawClass, ByteBufferBuilder bytes) {
            this.type = type;
            this.drawClass = drawClass;
            this.bytes = bytes;
            this.builder = new BufferBuilder(bytes, type.mode(), type.format());
            VertexFormat format = type.format();
            this.text = format == DefaultVertexFormat.POSITION_COLOR_TEX_LIGHTMAP || format == DefaultVertexFormat.POSITION_COLOR_LIGHTMAP;
            this.lines = type.mode() == VertexFormat.Mode.LINES || type.mode() == VertexFormat.Mode.DEBUG_LINES;
        }
    }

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
        grouped = false;
        phase = PHASE_NONE;
        report();
    }

    /** Whether this buffer source's calls are being batched now. */
    public static boolean owns(Object bufferSource) {
        return source == bufferSource && !flushing;
    }

    public static void startGroup() {
        if (source == null) return;
        closeRequest();
        grouped = true;
        newGroup();
        order.startGroup();
    }

    public static void endGroup() {
        if (source == null) return;
        closeRequest();
        grouped = false;
        phase = PHASE_NONE;
        unitItem = tagItem = -1;
        order.endGroup();
    }

    private static void newGroup() {
        groupKey++;
        phase = PHASE_START;
        unitItem = tagItem = -1;
    }

    /** Draw class of a render type, or {@link #NOT_BATCHED}; cached per render type instance. */
    static int classify(RenderType type) {
        int known = classes.getOrDefault(type, Integer.MIN_VALUE);
        if (known != Integer.MIN_VALUE) return known;
        int computed = compute(type);
        if (computed == SEE_THROUGH && !TAG_ORDER) computed = TRANSLUCENT;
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
        closeRequest();
        Batch batch = pending.get(type);
        if (batch == null) {
            if (pending.size() >= MAX_PENDING_TYPES) flush();
            batch = new Batch(type, drawClass, pool.isEmpty() ? new ByteBufferBuilder(INITIAL_BUFFER_BYTES) : pool.pop());
            pending.put(type, batch);
        }
        openRequest(batch, drawClass);
        if (drawClass != SEE_THROUGH) order.use(type, drawClass);
        return batch.builder;
    }

    // ---- Who wrote what ----

    private static int vertices(BufferBuilder builder) {
        return ((BufferBuilderVerticesAccessor) (Object) builder).direct$vertices();
    }

    private static void openRequest(Batch batch, int drawClass) {
        if (!grouped && phase == PHASE_NONE) newGroup(); // a run of requests outside any entity is a model of its own
        int item, role;
        if (drawClass == SEE_THROUGH) {
            if (phase != PHASE_TAG) {
                tagItem = tags.addTag(groupKey, 0);
                phase = PHASE_TAG;
                anyTag = true;
            }
            item = tagItem;
            role = ROLE_SEE_THROUGH;
        } else if ((phase == PHASE_TAG || phase == PHASE_AFTER) && batch.text) {
            // The tag's own letters, drawn right after its see-through part.
            phase = PHASE_AFTER;
            item = tagItem;
            role = ROLE_AFTER;
            if (drawClass == TRANSLUCENT) tags.addFlags(item, SeeThroughOrder.POST_TRANSLUCENT);
            else if (drawClass == DECAL) tags.addFlags(item, SeeThroughOrder.POST_DECAL);
        } else {
            // Geometry. What follows a tag (a shadow, a minecart drawn after its tag) is a unit of its own.
            if (phase == PHASE_TAG || phase == PHASE_AFTER) unitItem = -1;
            if (unitItem < 0) unitItem = tags.addUnit(groupKey, grouped ? 0 : SeeThroughOrder.OUTSIDE);
            phase = PHASE_UNIT;
            item = unitItem;
            role = ROLE_UNIT;
            tags.addFlags(item, drawClass == TRANSLUCENT ? SeeThroughOrder.UNIT_TRANSLUCENT
                    : drawClass == DECAL ? SeeThroughOrder.UNIT_SOLID | SeeThroughOrder.UNIT_DECAL : SeeThroughOrder.UNIT_SOLID);
        }
        current = batch;
        currentItem = item;
        currentRole = role;
    }

    private static void closeRequest() {
        Batch batch = current;
        if (batch == null) return;
        current = null;
        int end = vertices(batch.builder);
        if (end > batch.recorded) {
            record(batch, batch.recorded, end, currentItem, currentRole);
            batch.recorded = end;
        }
        batch.lastItem = currentItem;
        batch.lastRole = currentRole;
    }

    private static void record(Batch batch, int start, int end, int item, int role) {
        int last = records - 1;
        if (last >= 0 && recordBatch[last] == batch && recordItem[last] == item && recordRole[last] == role
                && recordEnd[last] == start) {
            recordEnd[last] = end;
            return;
        }
        if (records == recordBatch.length) {
            int size = records * 2;
            recordBatch = Arrays.copyOf(recordBatch, size);
            recordStart = Arrays.copyOf(recordStart, size);
            recordEnd = Arrays.copyOf(recordEnd, size);
            recordItem = Arrays.copyOf(recordItem, size);
            recordRole = Arrays.copyOf(recordRole, size);
        }
        recordBatch[records] = batch;
        recordStart[records] = start;
        recordEnd[records] = end;
        recordItem[records] = item;
        recordRole[records++] = role;
    }

    private static void resetWindowState() {
        Arrays.fill(recordBatch, 0, records, null);
        records = 0;
        current = null;
        tags.reset();
        anyTag = false;
        unitItem = tagItem = -1;
        phase = grouped ? PHASE_START : PHASE_NONE;
    }

    // ---- Drawing ----

    /** Draws everything batched so far, class by class in {@link BatchOrder} order (in layers when there are tags). */
    public static void flush() {
        if (flushing) return;
        closeRequest();
        if (pending.isEmpty()) {
            order.reset();
            resetWindowState();
            return;
        }
        flushing = true;
        List<RenderType> sequence = order.order();
        try {
            if (anyTag) drawLayered(sequence);
            else drawPlain(sequence);
        } catch (RuntimeException exception) {
            // Never leave the game without entities: vanilla takes over for the rest of the session.
            broken = true;
            source = null;
            Direct.LOGGER.error("Direct batched entity rendering disabled after a draw failed", exception);
            throw exception;
        } finally {
            for (Batch batch : pending.values()) {
                // Only after a failure is anything left: drop its vertices.
                if (batch.mesh != null) batch.mesh.close();
                if (batch.slotMesh != null) {
                    for (MeshData mesh : batch.slotMesh) if (mesh != null) mesh.close();
                    for (ByteBufferBuilder bytes : batch.slotBytes) if (bytes != null) {
                        bytes.discard();
                        release(bytes);
                    }
                }
                batch.bytes.discard();
                release(batch.bytes);
            }
            pending.clear();
            order.reset();
            resetWindowState();
            flushing = false;
        }
    }

    private static void drawPlain(List<RenderType> sequence) {
        for (RenderType type : sequence) {
            Batch batch = pending.remove(type);
            if (batch == null) continue;
            MeshData mesh = batch.builder.build();
            if (mesh != null) {
                if (type.sortOnUpload()) mesh.sortQuads(batch.bytes, RenderSystem.getVertexSorting());
                type.draw(mesh);
                windowDraws++;
            }
            release(batch.bytes);
        }
    }

    private static void drawLayered(List<RenderType> sequence) {
        layeredWindows++;
        // 1. Meshes, with any vertices written outside a request given to the last request of their buffer.
        for (Batch batch : pending.values()) {
            int total = vertices(batch.builder);
            if (total > batch.recorded) {
                record(batch, batch.recorded, total, batch.lastItem, batch.lastRole);
                batch.recorded = total;
            }
            batch.mesh = batch.builder.build();
        }
        // 2. Screen rectangle of each unit, tag and after-part: every vertex projected as the vertex shaders do.
        int items = tags.size();
        if (box.length < items * 4) {
            box = new float[items * 8];
            afterBox = new float[items * 8];
        }
        for (int i = 0; i < items; i++) {
            emptyRect(box, i);
            emptyRect(afterBox, i);
        }
        Matrix4f clip = new Matrix4f(RenderSystem.getProjectionMatrix()).mul(RenderSystem.getModelViewMatrix());
        var window = Minecraft.getInstance().getWindow();
        int width = Math.max(1, window.getWidth()), height = Math.max(1, window.getHeight());
        // The lines shader widens each line by half its width on each side (2.5 pixels wide at 1080p, more above).
        float linePixels = Math.max(2.5f, width / 1920f * 2.5f) * 0.5f + 1f;
        for (int r = 0; r < records; r++) {
            Batch batch = recordBatch[r];
            if (batch.mesh == null || recordItem[r] < 0) continue;
            float extra = batch.lines ? linePixels : 0f;
            grow(recordRole[r] == ROLE_AFTER ? afterBox : box, recordItem[r], batch, recordStart[r], recordEnd[r], clip,
                    extra * 2f / width, extra * 2f / height);
        }
        // Half a pixel of margin for rounding: a pixel is drawn only if its centre lies inside a primitive.
        float marginX = 1f / width, marginY = 1f / height;
        for (int i = 0; i < items; i++) {
            int at = i * 4;
            if (box[at] <= box[at + 2]) tags.setRect(i, box[at] - marginX, box[at + 1] - marginY, box[at + 2] + marginX, box[at + 3] + marginY);
            if (afterBox[at] <= afterBox[at + 2]) {
                tags.setAfterRect(i, afterBox[at] - marginX, afterBox[at + 1] - marginY, afterBox[at + 2] + marginX,
                        afterBox[at + 3] + marginY);
            }
        }
        // 3. Layers.
        tags.solve();
        int slots = tags.slots();
        layers += tags.levels();
        int[] recordSlot = new int[records];
        for (int r = 0; r < records; r++) {
            int item = recordItem[r];
            recordSlot[r] = item < 0 ? slots - 1 : switch (recordRole[r]) {
                case ROLE_SEE_THROUGH -> tags.seeThroughSlot(item);
                case ROLE_AFTER -> tags.afterSlot(item);
                default -> tags.unitSlot(item);
            };
        }
        // 4. Split each buffer into the slots its vertices belong to.
        for (Batch batch : pending.values()) {
            if (batch.mesh == null || batch.drawClass == SEE_THROUGH) continue;
            split(batch, recordSlot, slots);
        }
        List<List<Chunk>> chunks = new ArrayList<>(slots);
        for (int s = 0; s < slots; s++) chunks.add(null);
        try {
            chunkSeeThrough(recordSlot, chunks);
            // 5. Draw slot by slot.
            for (int slot = 0; slot < slots; slot++) {
                if (tags.slotKind(slot) == SeeThroughOrder.SLOT_SEE_THROUGH) {
                    List<Chunk> list = chunks.get(slot);
                    if (list == null) continue;
                    for (Chunk chunk : list) {
                        RenderType type = chunk.batch().type;
                        if (type.sortOnUpload()) chunk.mesh().sortQuads(chunk.bytes(), RenderSystem.getVertexSorting());
                        type.draw(chunk.mesh());
                        windowDraws++;
                    }
                    continue;
                }
                for (RenderType type : sequence) {
                    Batch batch = pending.get(type);
                    if (batch == null || batch.slotMesh == null) continue;
                    MeshData mesh = batch.slotMesh[slot];
                    if (mesh == null) continue;
                    batch.slotMesh[slot] = null;
                    ByteBufferBuilder bytes = batch.slotBytes[slot] != null ? batch.slotBytes[slot] : batch.bytes;
                    if (type.sortOnUpload()) mesh.sortQuads(bytes, RenderSystem.getVertexSorting());
                    type.draw(mesh);
                    windowDraws++;
                }
            }
        } finally {
            for (List<Chunk> list : chunks) {
                if (list == null) continue;
                for (Chunk chunk : list) {
                    chunk.mesh().close();
                    chunk.bytes().discard();
                    release(chunk.bytes());
                }
            }
        }
        // Copies drawn: their buffers go back to the pool; the batches' own buffers are released by flush().
        for (Batch batch : pending.values()) {
            if (batch.slotBytes == null) continue;
            for (int s = 0; s < batch.slotBytes.length; s++) {
                if (batch.slotBytes[s] == null) continue;
                if (batch.slotMesh[s] != null) batch.slotMesh[s].close();
                batch.slotMesh[s] = null;
                batch.slotBytes[s].discard();
                release(batch.slotBytes[s]);
                batch.slotBytes[s] = null;
            }
        }
    }

    /** Puts a buffer's vertices in the slots they belong to: the largest slot keeps the mesh, the others get copies. */
    private static void split(Batch batch, int[] recordSlot, int slots) {
        batch.slotMesh = new MeshData[slots];
        batch.slotBytes = new ByteBufferBuilder[slots];
        int[] perSlot = new int[slots];
        VertexFormat.Mode mode = batch.type.mode();
        VertexFormat format = batch.type.format();
        int stride = format.getVertexSize(), position = format.getOffset(VertexFormatElement.POSITION);
        int primitive = mode == VertexFormat.Mode.QUADS ? 4 : mode == VertexFormat.Mode.TRIANGLES ? 3 : 0;
        // Splitting leaves the copied primitives in place with zero area: only for quads and triangles with a position.
        boolean aligned = primitive > 0 && position >= 0;
        int latest = 0;
        for (int r = 0; r < records; r++) {
            if (recordBatch[r] != batch) continue;
            perSlot[recordSlot[r]] += recordEnd[r] - recordStart[r];
            latest = Math.max(latest, recordSlot[r]);
            if (primitive > 0 && (recordStart[r] % primitive != 0 || recordEnd[r] % primitive != 0)) aligned = false;
        }
        int used = 0, keep = latest;
        for (int s = 0; s < slots; s++) {
            if (perSlot[s] == 0) continue;
            used++;
            if (perSlot[s] > perSlot[keep]) keep = s;
        }
        if (used <= 1 || !aligned) {
            // One slot, or vertices that cannot be split by primitive (lines): the whole buffer in its latest slot.
            batch.slotMesh[used <= 1 ? keep : latest] = batch.mesh;
            batch.mesh = null;
            return;
        }
        long base = MemoryUtil.memAddress(batch.mesh.vertexBuffer());
        for (int s = 0; s < slots; s++) {
            if (s == keep || perSlot[s] == 0) continue;
            ByteBufferBuilder bytes = pool.isEmpty() ? new ByteBufferBuilder(INITIAL_BUFFER_BYTES) : pool.pop();
            batch.slotBytes[s] = bytes;
            long to = bytes.reserve(perSlot[s] * stride);
            for (int r = 0; r < records; r++) {
                if (recordBatch[r] != batch || recordSlot[r] != s) continue;
                int count = recordEnd[r] - recordStart[r];
                long from = base + (long) recordStart[r] * stride;
                MemoryUtil.memCopy(from, to, (long) count * stride);
                to += (long) count * stride;
                // The kept mesh still holds these vertices: collapse each primitive onto its first corner.
                collapse(from + position, count, primitive, stride);
                emptiedVertices += count;
            }
            copiedVertices += perSlot[s];
            ByteBufferBuilder.Result result = bytes.build();
            if (result != null) batch.slotMesh[s] = mesh(result, format, mode, perSlot[s]);
        }
        batch.slotMesh[keep] = batch.mesh;
        batch.mesh = null;
    }

    private static MeshData mesh(ByteBufferBuilder.Result result, VertexFormat format, VertexFormat.Mode mode, int vertexCount) {
        return new MeshData(result, new MeshData.DrawState(format, vertexCount, mode.indexCount(vertexCount), mode,
                VertexFormat.IndexType.least(vertexCount)));
    }

    /** Zero-area primitives draw no pixel: every corner of each primitive takes the first corner's position. */
    private static void collapse(long first, int count, int primitive, int stride) {
        for (int v = 0; v + primitive <= count; v += primitive) {
            long corner = first + (long) v * stride;
            float x = MemoryUtil.memGetFloat(corner), y = MemoryUtil.memGetFloat(corner + 4), z = MemoryUtil.memGetFloat(corner + 8);
            for (int k = 1; k < primitive; k++) {
                long other = corner + (long) k * stride;
                MemoryUtil.memPutFloat(other, x);
                MemoryUtil.memPutFloat(other + 4, y);
                MemoryUtil.memPutFloat(other + 8, z);
            }
        }
    }

    /**
     * See-through slots keep list order: consecutive requests of one type become one copy (one per tag for types
     * vanilla sorts on upload, since vanilla sorts each tag's quads alone).
     */
    private static void chunkSeeThrough(int[] recordSlot, List<List<Chunk>> chunks) {
        int[] taken = new int[16];
        for (int slot = 0; slot < chunks.size(); slot++) {
            if (tags.slotKind(slot) != SeeThroughOrder.SLOT_SEE_THROUGH) continue;
            int r = 0;
            while (r < records) {
                if (recordRole[r] != ROLE_SEE_THROUGH || recordSlot[r] != slot || recordBatch[r].mesh == null) {
                    r++;
                    continue;
                }
                Batch batch = recordBatch[r];
                int item = recordItem[r], count = 0, vertices = 0, next = r;
                // Take this record and the following ones of this slot while they use the same type.
                for (; next < records; next++) {
                    if (recordRole[next] != ROLE_SEE_THROUGH || recordSlot[next] != slot) continue;
                    if (recordBatch[next] != batch || (batch.type.sortOnUpload() && recordItem[next] != item)) break;
                    if (count == taken.length) taken = Arrays.copyOf(taken, count * 2);
                    taken[count++] = next;
                    vertices += recordEnd[next] - recordStart[next];
                }
                r = taken[count - 1] + 1;
                VertexFormat format = batch.type.format();
                int stride = format.getVertexSize();
                long base = MemoryUtil.memAddress(batch.mesh.vertexBuffer());
                ByteBufferBuilder bytes = pool.isEmpty() ? new ByteBufferBuilder(INITIAL_BUFFER_BYTES) : pool.pop();
                long to = bytes.reserve(vertices * stride);
                for (int k = 0; k < count; k++) {
                    int c = taken[k], length = recordEnd[c] - recordStart[c];
                    MemoryUtil.memCopy(base + (long) recordStart[c] * stride, to, (long) length * stride);
                    to += (long) length * stride;
                }
                ByteBufferBuilder.Result result = bytes.build();
                if (result == null) {
                    release(bytes);
                    continue;
                }
                if (chunks.get(slot) == null) chunks.set(slot, new ArrayList<>());
                chunks.get(slot).add(new Chunk(batch, mesh(result, format, batch.type.mode(), vertices), bytes));
            }
        }
    }

    private static void emptyRect(float[] rects, int item) {
        int at = item * 4;
        rects[at] = rects[at + 1] = Float.POSITIVE_INFINITY;
        rects[at + 2] = rects[at + 3] = Float.NEGATIVE_INFINITY;
    }

    /** The whole screen (the solver clips rectangles to it). */
    private static void fullRect(float[] rects, int at) {
        rects[at] = rects[at + 1] = Float.NEGATIVE_INFINITY;
        rects[at + 2] = rects[at + 3] = Float.POSITIVE_INFINITY;
    }

    /**
     * Grows an item's screen rectangle over vertices {@code [start, end)} of a batch, each projected with the matrices the
     * vertex shaders use; the whole screen when one is behind the camera (its primitive may cover anything) or the
     * format has no position. {@code extraX}/{@code extraY} widen the result (lines).
     */
    private static void grow(float[] rects, int item, Batch batch, int start, int end, Matrix4f clip, float extraX, float extraY) {
        int at = item * 4;
        if (rects[at] == Float.NEGATIVE_INFINITY) return;
        VertexFormat format = batch.type.format();
        int position = format.getOffset(VertexFormatElement.POSITION);
        if (position < 0) {
            fullRect(rects, at);
            return;
        }
        int stride = format.getVertexSize();
        long address = MemoryUtil.memAddress(batch.mesh.vertexBuffer()) + (long) start * stride + position;
        float m00 = clip.m00(), m01 = clip.m01(), m03 = clip.m03(), m10 = clip.m10(), m11 = clip.m11(), m13 = clip.m13();
        float m20 = clip.m20(), m21 = clip.m21(), m23 = clip.m23(), m30 = clip.m30(), m31 = clip.m31(), m33 = clip.m33();
        float minX = Float.POSITIVE_INFINITY, minY = Float.POSITIVE_INFINITY, maxX = Float.NEGATIVE_INFINITY, maxY = Float.NEGATIVE_INFINITY;
        for (int v = start; v < end; v++, address += stride) {
            float x = MemoryUtil.memGetFloat(address), y = MemoryUtil.memGetFloat(address + 4), z = MemoryUtil.memGetFloat(address + 8);
            float w = m03 * x + m13 * y + m23 * z + m33;
            if (!(w > 1e-4f)) {
                fullRect(rects, at);
                return;
            }
            float inverse = 1f / w;
            float sx = (m00 * x + m10 * y + m20 * z + m30) * inverse, sy = (m01 * x + m11 * y + m21 * z + m31) * inverse;
            if (sx < minX) minX = sx;
            if (sx > maxX) maxX = sx;
            if (sy < minY) minY = sy;
            if (sy > maxY) maxY = sy;
        }
        if (!(minX <= maxX && minY <= maxY)) return;
        rects[at] = Math.min(rects[at], minX - extraX);
        rects[at + 1] = Math.min(rects[at + 1], minY - extraY);
        rects[at + 2] = Math.max(rects[at + 2], maxX + extraX);
        rects[at + 3] = Math.max(rects[at + 3], maxY + extraY);
    }

    private static void release(ByteBufferBuilder bytes) {
        // Layered windows use a copy buffer per extra slot of a type: keep room for about two per type.
        if (pool.size() < 2 * MAX_PENDING_TYPES) pool.push(bytes);
        else bytes.close();
    }

    private static void report() {
        if (!DEBUG || System.nanoTime() - lastReport < 20_000_000_000L) return;
        lastReport = System.nanoTime();
        Direct.LOGGER.info("Direct batched entities: {} draws for {} batched buffer requests in {} windows ({} barriers) in 20 s;"
                        + " name tags kept in vanilla order in {} windows ({} layers, {} vertices copied apart, {} emptied in place)",
                windowDraws, windowUses, windows, barriers, layeredWindows, layers, copiedVertices, emptiedVertices);
        windowDraws = windowUses = windows = barriers = layeredWindows = layers = copiedVertices = emptiedVertices = 0;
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
     * with an equal-depth test or a depth offset (drawn over geometry already in place). Without a {@code <=} or
     * equal depth test, the result depends on order, not depth: see-through (name tags). Everything else that blends
     * or skips the depth write is translucent and comes last.
     */
    static int classOf(boolean noBlend, boolean equalDepthTest, boolean lequalDepthTest, boolean colorDepthWrite,
            boolean noLayering) {
        if (!equalDepthTest && !lequalDepthTest) return SEE_THROUGH;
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
