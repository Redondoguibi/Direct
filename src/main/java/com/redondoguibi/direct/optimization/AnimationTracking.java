package com.redondoguibi.direct.optimization;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.lwjgl.system.MemoryUtil;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.blaze3d.vertex.VertexFormatElement;

import it.unimi.dsi.fastutil.ints.IntArrayList;

import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.core.SectionPos;

/**
 * Sodium's "animate only visible textures" for the block atlas, with wider detection than Sodium's.
 * An animated sprite keeps uploading frames only while something on screen uses it:
 * <ul>
 *   <li><b>Terrain.</b> When a section is meshed, the UV centroid of every quad of every layer is
 *   looked up among the animated sprites' atlas rectangles, so fluids, connected textures and
 *   {@code AddSectionGeometryEvent} renderers are covered without knowing how they pick sprites.
 *   At each animation tick, the sections of the current {@code visibleSections} mark their sprites.</li>
 *   <li><b>Everything drawn immediately</b> (items in hand, on the ground and in GUIs, block entities,
 *   falling blocks, modded renderers): on the frame after each tick, every immediate draw whose
 *   sampler 0 is the block atlas has its UVs looked up the same way.</li>
 * </ul>
 * A skipped sprite still advances its frame counter exactly like vanilla, and uploads its current
 * frame as soon as it becomes visible again, so it never shows a frame vanilla would not show at
 * that time for longer than one tick. Instanced renderers that sample the atlas without passing
 * through the vanilla upload path (Flywheel) are not observable; the feature is off with them.
 */
public final class AnimationTracking {
    private static final int GRID = 64;

    /** Immutable snapshot of the animated sprites of the current block atlas. */
    static final class Index {
        final int version;
        final int glTexture;
        final AnimatedSpriteState[] states;
        final float[] u0, u1, v0, v1;
        final int[][] cells;

        Index(int version, int glTexture, AnimatedSpriteState[] states, float[] u0, float[] u1, float[] v0, float[] v1) {
            this.version = version;
            this.glTexture = glTexture;
            this.states = states;
            this.u0 = u0;
            this.u1 = u1;
            this.v0 = v0;
            this.v1 = v1;
            IntArrayList[] lists = new IntArrayList[GRID * GRID];
            for (int i = 0; i < states.length; i++) {
                int cx0 = cell(u0[i]), cx1 = cell(Math.nextDown(u1[i])), cy0 = cell(v0[i]), cy1 = cell(Math.nextDown(v1[i]));
                for (int cy = cy0; cy <= cy1; cy++) {
                    for (int cx = cx0; cx <= cx1; cx++) {
                        int c = cy * GRID + cx;
                        if (lists[c] == null) lists[c] = new IntArrayList(2);
                        lists[c].add(i);
                    }
                }
            }
            this.cells = new int[GRID * GRID][];
            for (int c = 0; c < lists.length; c++) if (lists[c] != null) this.cells[c] = lists[c].toIntArray();
        }

        private static int cell(float coordinate) {
            int c = (int) (coordinate * GRID);
            return c < 0 ? 0 : Math.min(c, GRID - 1);
        }

        /** Animated sprite whose rectangle contains the point, or -1. */
        int find(float u, float v) {
            if (!(u >= 0.0F && u < 1.0F && v >= 0.0F && v < 1.0F)) return -1;
            int[] candidates = this.cells[cell(v) * GRID + cell(u)];
            if (candidates == null) return -1;
            for (int i : candidates) {
                if (u >= this.u0[i] && u < this.u1[i] && v >= this.v0[i] && v < this.v1[i]) return i;
            }
            return -1;
        }
    }

    /** Sprites of one meshed section, valid for one index version. */
    record SectionSprites(int version, int[] sprites) {}

    private static volatile Index index;
    private static int versions;
    private static int tick;
    private static boolean scanImmediate;
    private static final Map<Long, SectionSprites> SECTIONS = new ConcurrentHashMap<>();

    private AnimationTracking() {}

    // ---- atlas lifecycle (render thread) ----

    /** Rebuilds the index after the block atlas uploads new sprites (resource load or reload). */
    public static void rebuild(int glTexture, Iterable<TextureAtlasSprite> sprites) {
        List<TextureAtlasSprite> animated = new ArrayList<>();
        for (TextureAtlasSprite sprite : sprites) {
            if (((AnimatedSpriteState) sprite.contents()).direct$animated()) animated.add(sprite);
        }
        int count = animated.size();
        AnimatedSpriteState[] states = new AnimatedSpriteState[count];
        float[] u0 = new float[count], u1 = new float[count], v0 = new float[count], v1 = new float[count];
        for (int i = 0; i < count; i++) {
            TextureAtlasSprite sprite = animated.get(i);
            AnimatedSpriteState state = (AnimatedSpriteState) sprite.contents();
            state.direct$setTrackIndex(i);
            state.direct$setLastActiveTick(tick); // animate until the first visibility pass has run
            state.direct$setStale(false);
            states[i] = state;
            u0[i] = Math.min(sprite.getU0(), sprite.getU1());
            u1[i] = Math.max(sprite.getU0(), sprite.getU1());
            v0[i] = Math.min(sprite.getV0(), sprite.getV1());
            v1[i] = Math.max(sprite.getV0(), sprite.getV1());
        }
        SECTIONS.clear();
        index = new Index(++versions, glTexture, states, u0, u1, v0, v1);
    }

    public static void clear() {
        index = null;
        SECTIONS.clear();
    }

    /** Start of a block atlas animation tick: marks sprites of visible sections, then lets tickers decide. */
    public static void onBlockAtlasTick(List<? extends SectionVisibilityStamp> visibleSections, EntitySectionCulling.Sections lookup) {
        tick++;
        scanImmediate = true;
        Index current = index;
        if (current == null || visibleSections == null || lookup == null || SECTIONS.isEmpty()) return;
        int generation = SectionVisibility.beginGeneration();
        SectionVisibility.stampIfNeeded(visibleSections);
        for (Iterator<Map.Entry<Long, SectionSprites>> iterator = SECTIONS.entrySet().iterator(); iterator.hasNext(); ) {
            Map.Entry<Long, SectionSprites> entry = iterator.next();
            SectionSprites sprites = entry.getValue();
            if (sprites.version() != current.version) {
                iterator.remove();
                continue;
            }
            long key = entry.getKey();
            SectionVisibilityStamp section = lookup.direct$sectionAt(SectionPos.x(key), SectionPos.y(key), SectionPos.z(key));
            if (section == null) {
                // Outside the loaded view area: it will be meshed (and recorded) again when it returns.
                iterator.remove();
            } else if (section.direct$visibleFrame() == generation) {
                for (int sprite : sprites.sprites()) current.states[sprite].direct$setLastActiveTick(tick);
            }
        }
    }

    /** End of a rendered frame: only the frame right after a tick scans immediate draws. */
    public static void endFrame() {
        scanImmediate = false;
    }

    /** Ticker decision: untracked sprites always animate; tracked ones while seen in the last tick. */
    public static boolean shouldAnimate(AnimatedSpriteState state) {
        int slot = state.direct$trackIndex();
        if (slot < 0) return true;
        Index current = index;
        if (current == null || slot >= current.states.length || current.states[slot] != state) return true;
        return state.direct$lastActiveTick() >= tick - 1;
    }

    // ---- terrain (chunk worker threads) ----

    /** Records which animated sprites a freshly meshed section uses. */
    public static void recordSection(SectionPos position, Iterable<MeshData> layers) {
        long key = position.asLong();
        Index current = index;
        if (current == null || current.states.length == 0) {
            SECTIONS.remove(key);
            return;
        }
        boolean[] seen = new boolean[current.states.length];
        int found = 0;
        for (MeshData mesh : layers) found += scan(mesh, current, seen);
        if (found == 0) {
            SECTIONS.remove(key);
            return;
        }
        int[] sprites = new int[found];
        for (int i = 0, n = 0; i < seen.length; i++) if (seen[i]) sprites[n++] = i;
        SECTIONS.put(key, new SectionSprites(current.version, sprites));
    }

    // ---- immediate draws (render thread) ----

    public static void onImmediateUpload(MeshData mesh) {
        if (!scanImmediate) return;
        Index current = index;
        if (current == null || current.states.length == 0 || RenderSystem.getShaderTexture(0) != current.glTexture) return;
        boolean[] seen = new boolean[current.states.length];
        if (scan(mesh, current, seen) == 0) return;
        for (int i = 0; i < seen.length; i++) if (seen[i]) current.states[i].direct$setLastActiveTick(tick);
    }

    /** Marks every animated sprite referenced by the mesh; returns how many new ones were seen. */
    static int scan(MeshData mesh, Index current, boolean[] seen) {
        MeshData.DrawState state = mesh.drawState();
        VertexFormat format = state.format();
        if (!format.contains(VertexFormatElement.UV0)) return 0;
        int stride = format.getVertexSize();
        int uv = format.getOffset(VertexFormatElement.UV0);
        int vertices = state.vertexCount();
        var buffer = mesh.vertexBuffer();
        if (stride <= 0 || uv < 0 || (long) vertices * stride > buffer.remaining()) return 0;
        long base = MemoryUtil.memAddress(buffer) + uv;
        int group = switch (state.mode()) {
            case QUADS -> 4;
            case TRIANGLES -> 3;
            default -> 1;
        };
        return scan(base, stride, vertices, group, current, seen);
    }

    /** Looks up the UV centroid of each primitive ({@code group} vertices); single vertices otherwise. */
    static int scan(long uvAddress, int stride, int vertices, int group, Index current, boolean[] seen) {
        int found = 0;
        float scale = 1.0F / group;
        long address = uvAddress;
        for (int first = 0; first + group <= vertices; first += group) {
            float u = 0.0F, v = 0.0F;
            for (int k = 0; k < group; k++) {
                u += MemoryUtil.memGetFloat(address);
                v += MemoryUtil.memGetFloat(address + 4);
                address += stride;
            }
            int sprite = current.find(u * scale, v * scale);
            if (sprite >= 0 && !seen[sprite]) {
                seen[sprite] = true;
                found++;
            }
        }
        return found;
    }

    // ---- test hooks ----

    static Index index() {
        return index;
    }

    static int tick() {
        return tick;
    }

    static int trackedSections() {
        return SECTIONS.size();
    }

    static Index testIndex(AnimatedSpriteState[] states, float[] u0, float[] u1, float[] v0, float[] v1) {
        for (int i = 0; i < states.length; i++) states[i].direct$setTrackIndex(i);
        Index created = new Index(++versions, 0, states, u0, u1, v0, v1);
        index = created;
        SECTIONS.clear();
        return created;
    }

    static void testTick() {
        tick++;
    }
}
