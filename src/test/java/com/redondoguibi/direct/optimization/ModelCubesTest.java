package com.redondoguibi.direct.optimization;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Random;
import java.util.Set;

import org.joml.Quaternionf;
import org.junit.jupiter.api.Test;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;

import net.minecraft.client.model.geom.ModelPart;
import net.minecraft.core.Direction;

/** The corner-shared cube compile must write exactly the vertex stream of vanilla's {@code Cube.compile}. */
class ModelCubesTest {
    /** Records every value a vertex consumer receives, as raw bits. */
    private static final class Recorder implements VertexConsumer {
        final List<Integer> values = new ArrayList<>();

        private VertexConsumer put(float... floats) {
            for (float f : floats) values.add(Float.floatToRawIntBits(f));
            return this;
        }

        @Override public VertexConsumer addVertex(float x, float y, float z) { return put(x, y, z); }
        @Override public VertexConsumer setColor(int r, int g, int b, int a) { values.add(r); values.add(g); values.add(b); values.add(a); return this; }
        @Override public VertexConsumer setUv(float u, float v) { return put(u, v); }
        @Override public VertexConsumer setUv1(int u, int v) { values.add(u); values.add(v); return this; }
        @Override public VertexConsumer setUv2(int u, int v) { values.add(u); values.add(v); return this; }
        @Override public VertexConsumer setNormal(float x, float y, float z) { return put(x, y, z); }
    }

    @Test
    void identicalVertexStream() {
        Random random = new Random(42);
        for (int round = 0; round < 2000; round++) {
            Set<Direction> faces = EnumSet.noneOf(Direction.class);
            for (Direction direction : Direction.values()) if (round % 7 == 0 || random.nextInt(5) > 0) faces.add(direction);
            ModelPart.Cube cube = new ModelPart.Cube(random.nextInt(64), random.nextInt(64),
                    random.nextFloat() * 16 - 8, random.nextFloat() * 16 - 8, random.nextFloat() * 16 - 8,
                    random.nextInt(9), random.nextInt(9), random.nextInt(9),
                    random.nextFloat() * 0.6f, random.nextFloat() * 0.6f, random.nextFloat() * 0.6f,
                    random.nextBoolean(), 64f, 32f, faces);
            PoseStack stack = new PoseStack();
            stack.translate(random.nextFloat() * 40 - 20, random.nextFloat() * 40 - 20, random.nextFloat() * 40 - 20);
            stack.mulPose(new Quaternionf().rotateXYZ(random.nextFloat() * 7, random.nextFloat() * 7, random.nextFloat() * 7));
            if (random.nextBoolean()) stack.scale(random.nextFloat() * 2 - 1, random.nextFloat() * 2, 0.9375f);
            int light = random.nextInt(), overlay = random.nextInt(), color = random.nextInt();

            Recorder expected = new Recorder();
            cube.compile(stack.last(), expected, light, overlay, color);
            ModelCubes.Shape shape = ModelCubes.of(cube);
            assertNotNull(shape, "cube fields must be readable");
            Recorder actual = new Recorder();
            shape.compile(stack.last(), actual, light, overlay, color);
            assertEquals(expected.values, actual.values, "round " + round);
            assertTrue(shape.corners.length <= 8, "a cube has at most 8 distinct corners, found " + shape.corners.length);
        }
    }
}
