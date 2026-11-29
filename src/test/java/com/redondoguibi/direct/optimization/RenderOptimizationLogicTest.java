package com.redondoguibi.direct.optimization;

import static org.junit.jupiter.api.Assertions.*;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.joml.Matrix4f;
import org.junit.jupiter.api.Test;

import net.minecraft.client.renderer.entity.CowRenderer;
import net.minecraft.client.renderer.entity.EndCrystalRenderer;
import net.minecraft.client.renderer.entity.GuardianRenderer;
import net.minecraft.client.renderer.entity.ItemEntityRenderer;
import net.minecraft.client.renderer.entity.player.PlayerRenderer;

/** Pure logic behind the render-side optimizations; the mixins themselves are checked in OptimizationMixinTargetsTest. */
class RenderOptimizationLogicTest {
    private static final class Stamp implements SectionVisibilityStamp {
        int frame = Integer.MIN_VALUE;
        @Override public int direct$visibleFrame() { return frame; }
        @Override public void direct$setVisibleFrame(int frame) { this.frame = frame; }
    }

    /** A grid where every listed section exists; anything else is "unknown" (null). */
    private static final class Grid implements EntitySectionCulling.Sections {
        final Map<Long, Stamp> sections = new HashMap<>();
        Stamp add(int x, int y, int z) {
            return sections.computeIfAbsent(key(x, y, z), k -> new Stamp());
        }
        static long key(int x, int y, int z) { return ((long) x & 0x1FFFFF) | (((long) y & 0x1FFFFF) << 21) | (((long) z & 0x1FFFFF) << 42); }
        @Override public SectionVisibilityStamp direct$sectionAt(int x, int y, int z) { return sections.get(key(x, y, z)); }
        @Override public int direct$minBuildHeight() { return -64; }
        @Override public int direct$maxBuildHeight() { return 320; }
    }

    @Test
    void sectionCoordinatesFloorNegativeValues() {
        assertEquals(0, EntitySectionCulling.sectionCoord(0.0));
        assertEquals(0, EntitySectionCulling.sectionCoord(15.999));
        assertEquals(1, EntitySectionCulling.sectionCoord(16.0));
        assertEquals(-1, EntitySectionCulling.sectionCoord(-0.001));
        assertEquals(-1, EntitySectionCulling.sectionCoord(-16.0));
        assertEquals(-2, EntitySectionCulling.sectionCoord(-16.001));
    }

    @Test
    void boxIsVisibleOnlyThroughAStampedOrUnknownSection() {
        Grid grid = new Grid();
        Stamp a = grid.add(0, 4, 0), b = grid.add(1, 4, 0);
        // Box spanning the x boundary between sections 0 and 1.
        assertFalse(EntitySectionCulling.anySectionVisible(14, 70, 2, 18, 72, 4, grid, 7));
        b.frame = 7;
        assertTrue(EntitySectionCulling.anySectionVisible(14, 70, 2, 18, 72, 4, grid, 7));
        b.frame = 6; // stamped in an older frame
        assertFalse(EntitySectionCulling.anySectionVisible(14, 70, 2, 18, 72, 4, grid, 7));
        a.frame = 7;
        assertTrue(EntitySectionCulling.anySectionVisible(14, 70, 2, 18, 72, 4, grid, 7));
        // A section the view area cannot resolve is never treated as occluded.
        assertTrue(EntitySectionCulling.anySectionVisible(40, 70, 2, 41, 72, 4, grid, 7));
    }

    @Test
    void stampingMarksEachSectionOncePerFrame() {
        Stamp a = new Stamp(), b = new Stamp();
        EntitySectionCulling.beginFrame();
        EntitySectionCulling.stampIfNeeded(List.of(a, b));
        int frame = EntitySectionCulling.currentFrame();
        assertEquals(frame, a.frame);
        a.frame = 0;
        EntitySectionCulling.stampIfNeeded(List.of(a, b)); // same frame: no second pass
        assertEquals(0, a.frame);
        EntitySectionCulling.beginFrame();
        EntitySectionCulling.stampIfNeeded(List.of(a));
        assertEquals(frame + 1, a.frame);
        assertEquals(frame, b.frame, "a section missing from this frame's list keeps its old stamp");
    }

    @Test
    void renderersWithCustomVisibilityAreNeverCulled() {
        assertTrue(EntitySectionCulling.cullableRenderer(CowRenderer.class));
        assertTrue(EntitySectionCulling.cullableRenderer(ItemEntityRenderer.class));
        assertTrue(EntitySectionCulling.cullableRenderer(PlayerRenderer.class));
        assertFalse(EntitySectionCulling.cullableRenderer(GuardianRenderer.class), "attack beam reaches outside the box");
        assertFalse(EntitySectionCulling.cullableRenderer(EndCrystalRenderer.class), "beam to the dragon");
        assertFalse(EntitySectionCulling.cullableRenderer(net.minecraft.client.renderer.entity.ShulkerRenderer.class));
        assertFalse(EntitySectionCulling.cullableRenderer(TestRenderer.class));
    }

    /** A modded renderer overriding the visibility test. */
    abstract static class TestRenderer extends CowRenderer {
        TestRenderer() { super(null); }
        @Override
        public boolean shouldRender(net.minecraft.world.entity.animal.Cow entity, net.minecraft.client.renderer.culling.Frustum frustum,
                double x, double y, double z) { return true; }
    }

    private static int[] quad(float[][] corners) {
        int[] data = new int[32];
        for (int i = 0; i < 4; i++) {
            data[i * 8] = Float.floatToRawIntBits(corners[i][0]);
            data[i * 8 + 1] = Float.floatToRawIntBits(corners[i][1]);
            data[i * 8 + 2] = Float.floatToRawIntBits(corners[i][2]);
        }
        return data;
    }

    @Test
    void edgeQuadsOfGeneratedItemsAreInvisibleHeadOn() {
        // Front (south) face of a layer: plane z = 8.5/16, normal +Z.
        assertFalse(GuiItemQuads.edgeOn(quad(new float[][]{{0, 1, 0.53125f}, {0, 0, 0.53125f}, {1, 0, 0.53125f}, {1, 1, 0.53125f}})));
        // Back (north) face: normal -Z, still a visible-area quad, kept.
        assertFalse(GuiItemQuads.edgeOn(quad(new float[][]{{1, 1, 0.46875f}, {1, 0, 0.46875f}, {0, 0, 0.46875f}, {0, 1, 0.46875f}})));
        // Side edge of one pixel: x constant, spans z -> perpendicular to the view.
        assertTrue(GuiItemQuads.edgeOn(quad(new float[][]{{0.25f, 0.5f, 0.46875f}, {0.25f, 0.5625f, 0.46875f},
                {0.25f, 0.5625f, 0.53125f}, {0.25f, 0.5f, 0.53125f}})));
        // Top edge: y constant.
        assertTrue(GuiItemQuads.edgeOn(quad(new float[][]{{0.25f, 0.5f, 0.46875f}, {0.3125f, 0.5f, 0.46875f},
                {0.3125f, 0.5f, 0.53125f}, {0.25f, 0.5f, 0.53125f}})));
        // A face rotated 45 degrees around Y faces the viewer partly: kept.
        assertFalse(GuiItemQuads.edgeOn(quad(new float[][]{{0, 1, 0}, {0, 0, 0}, {1, 0, 1}, {1, 1, 1}})));
        // Degenerate quad: no pixels either way.
        assertTrue(GuiItemQuads.edgeOn(quad(new float[][]{{0, 0, 0}, {0, 0, 0}, {0, 0, 0}, {0, 0, 0}})));
        // Non-finite data is left to vanilla.
        assertFalse(GuiItemQuads.edgeOn(quad(new float[][]{{Float.NaN, 0, 0}, {0, 1, 0}, {1, 1, 0}, {1, 0, 0}})));
    }

    @Test
    void onlyAxisAlignedMatricesCountAsStraightOn() {
        Matrix4f gui = new Matrix4f().translate(40, 30, 150).scale(16, -16, 16).translate(-0.5f, -0.5f, -0.5f);
        assertTrue(GuiItemQuads.rotationFree(gui));
        assertTrue(GuiItemQuads.rotationFree(new Matrix4f().setOrtho(0, 1920, 1080, 0, 1000, 21000)));
        assertFalse(GuiItemQuads.rotationFree(new Matrix4f(gui).rotateY((float) Math.toRadians(30))));
        assertFalse(GuiItemQuads.rotationFree(new Matrix4f(gui).rotateX((float) Math.toRadians(1))));
        Matrix4f perspective = new Matrix4f().perspective(1.2f, 16f / 9f, 0.05f, 1000f);
        assertNotEquals(0.0f, perspective.m23(), "perspective projections are recognised by m23");
    }
}
