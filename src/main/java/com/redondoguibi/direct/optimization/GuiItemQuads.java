package com.redondoguibi.direct.optimization;

import java.util.ArrayList;
import java.util.List;

import org.joml.Matrix4f;

import com.mojang.blaze3d.systems.RenderSystem;

import net.minecraft.client.renderer.block.model.BakedQuad;
import net.minecraft.client.resources.model.BakedModel;
import net.minecraft.core.Direction;
import net.minecraft.util.RandomSource;

/**
 * ModernFix perf.faster_item_rendering, made exact. A flat (untransformed) item model drawn in a
 * GUI is seen straight on through an orthographic projection, so every quad whose plane contains
 * the view direction projects to a zero-area line and produces no pixels. Generated item models
 * consist almost entirely of such edge quads (one per transparent-border pixel edge). Only those
 * are dropped; front and back faces are kept, so culling and translucency behave as before.
 *
 * <p>Applied only outside world rendering, with an orthographic projection, a rotation-free model
 * view and pose, and the model's own +Z axis pointing at the viewer. Rotated, mirrored or
 * perspective GUI rendering (3D inventory mods, in-world displays) falls back to vanilla.
 */
public final class GuiItemQuads {
    /** Added to SimpleBakedModel: the quads that can produce pixels when viewed straight on. */
    public interface Cache {
        List<BakedQuad> direct$guiQuads();

        void direct$setGuiQuads(List<BakedQuad> quads);
    }

    private static final float EPSILON = 1.0e-5F;
    private static int levelDepth;

    private GuiItemQuads() {}

    public static void enterLevel() {
        levelDepth++;
    }

    public static void exitLevel() {
        levelDepth--;
    }

    public static boolean renderingLevel() {
        return levelDepth > 0;
    }

    /** Whether the current GUI pose views the model's XY plane head-on through an orthographic projection. */
    public static boolean viewedStraightOn(Matrix4f pose) {
        if (!rotationFree(pose) || !(pose.m22() > 0.0F)) return false;
        Matrix4f projection = RenderSystem.getProjectionMatrix();
        if (projection.m23() != 0.0F || projection.m33() != 1.0F || !rotationFree(projection)) return false;
        Matrix4f modelView = RenderSystem.getModelViewMatrix();
        return rotationFree(modelView) && modelView.m22() > 0.0F;
    }

    static boolean rotationFree(Matrix4f m) {
        float scale = Math.max(Math.abs(m.m00()), Math.max(Math.abs(m.m11()), Math.abs(m.m22())));
        float limit = EPSILON * Math.max(scale, 1.0F);
        return Math.abs(m.m01()) <= limit && Math.abs(m.m02()) <= limit && Math.abs(m.m10()) <= limit
                && Math.abs(m.m12()) <= limit && Math.abs(m.m20()) <= limit && Math.abs(m.m21()) <= limit;
    }

    /** Quads of a SimpleBakedModel in vanilla's renderModelLists order, minus the edge-on ones. */
    @SuppressWarnings("deprecation") // the same three-argument getQuads vanilla's renderModelLists calls
    public static List<BakedQuad> visibleQuads(BakedModel model) {
        Cache cache = (Cache) model;
        List<BakedQuad> quads = cache.direct$guiQuads();
        if (quads == null) {
            List<BakedQuad> kept = new ArrayList<>();
            RandomSource random = RandomSource.create(42L);
            for (Direction direction : Direction.values()) keep(model.getQuads(null, direction, random), kept);
            keep(model.getQuads(null, null, random), kept);
            quads = List.copyOf(kept);
            cache.direct$setGuiQuads(quads);
        }
        return quads;
    }

    private static void keep(List<BakedQuad> source, List<BakedQuad> target) {
        for (int i = 0, size = source.size(); i < size; i++) {
            BakedQuad quad = source.get(i);
            if (!edgeOn(quad.getVertices())) target.add(quad);
        }
    }

    /** True for quads whose plane contains the Z axis, or that have no area: invisible head-on. */
    static boolean edgeOn(int[] vertices) {
        if (vertices.length < 12 || vertices.length % 4 != 0) return false;
        int stride = vertices.length / 4;
        if (stride < 3) return false;
        float x0 = Float.intBitsToFloat(vertices[0]), y0 = Float.intBitsToFloat(vertices[1]), z0 = Float.intBitsToFloat(vertices[2]);
        float x1 = Float.intBitsToFloat(vertices[stride]), y1 = Float.intBitsToFloat(vertices[stride + 1]), z1 = Float.intBitsToFloat(vertices[stride + 2]);
        float x2 = Float.intBitsToFloat(vertices[2 * stride]), y2 = Float.intBitsToFloat(vertices[2 * stride + 1]), z2 = Float.intBitsToFloat(vertices[2 * stride + 2]);
        float x3 = Float.intBitsToFloat(vertices[3 * stride]), y3 = Float.intBitsToFloat(vertices[3 * stride + 1]), z3 = Float.intBitsToFloat(vertices[3 * stride + 2]);
        // Cross product of the diagonals: twice the area vector of a planar quad.
        float ax = x2 - x0, ay = y2 - y0, az = z2 - z0;
        float bx = x3 - x1, by = y3 - y1, bz = z3 - z1;
        float nx = ay * bz - az * by, ny = az * bx - ax * bz, nz = ax * by - ay * bx;
        float length = (float) Math.sqrt(nx * nx + ny * ny + nz * nz);
        if (!Float.isFinite(length)) return false;
        return length == 0.0F || Math.abs(nz) <= 1.0e-4F * length;
    }
}
