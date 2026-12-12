package com.redondoguibi.direct.optimization;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;

import org.jetbrains.annotations.Nullable;
import org.joml.Matrix4f;
import org.joml.Vector3f;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;

import net.minecraft.client.model.geom.ModelPart;

/**
 * Entity model cubes with each corner transformed once. Vanilla's {@code ModelPart.Cube.compile} transforms the
 * position of every polygon vertex: 24 matrix products for the 8 corners a cube has, because the six faces share them
 * (each face's vertices hold the cube's own corner vectors). Here the distinct corner vectors are found once per cube
 * and transformed once per call; the vertices then take their corner's result. The operations per value are the same
 * ({@code pos / 16f}, then {@code Matrix4f.transformPosition}), so the vertex stream is identical bit for bit, in the
 * same order. Positions, UVs and normals are still read from the cube every call.
 *
 * <p>Embeddium/Sodium replace cube rendering entirely; Entity Model Features rebuilds model parts at run time. The
 * feature stays off with them.
 */
public final class ModelCubes {
    private ModelCubes() {}

    private static final Field POLYGONS, VERTICES, NORMAL, POS, U, V;
    private static final boolean READY;

    static {
        Field polygons = null, vertices = null, normal = null, pos = null, u = null, v = null;
        boolean ready;
        try {
            polygons = accessible(ModelPart.Cube.class.getDeclaredField("polygons"));
            Class<?> polygon = polygons.getType().getComponentType();
            vertices = accessible(polygon.getDeclaredField("vertices"));
            normal = accessible(polygon.getDeclaredField("normal"));
            Class<?> vertex = vertices.getType().getComponentType();
            pos = accessible(vertex.getDeclaredField("pos"));
            u = accessible(vertex.getDeclaredField("u"));
            v = accessible(vertex.getDeclaredField("v"));
            ready = true;
        } catch (ReflectiveOperationException | RuntimeException exception) {
            ready = false;
        }
        POLYGONS = polygons;
        VERTICES = vertices;
        NORMAL = normal;
        POS = pos;
        U = u;
        V = v;
        READY = ready;
    }

    private static Field accessible(Field field) {
        field.setAccessible(true);
        return field;
    }

    /** What one cube needs per call: its distinct corner vectors and, per polygon vertex, the corner it uses. */
    public static final class Shape {
        final Vector3f[] corners;
        final Vector3f[] normals;
        /** Start of each polygon's vertices in {@link #corner}, {@link #u} and {@link #v}; one extra end entry. */
        final int[] starts;
        final byte[] corner;
        final float[] u, v;

        Shape(Vector3f[] corners, Vector3f[] normals, int[] starts, byte[] corner, float[] u, float[] v) {
            this.corners = corners;
            this.normals = normals;
            this.starts = starts;
            this.corner = corner;
            this.u = u;
            this.v = v;
        }

        /** {@code ModelPart.Cube.compile}, with one transform per distinct corner. */
        public void compile(PoseStack.Pose pose, VertexConsumer buffer, int packedLight, int packedOverlay, int color) {
            Matrix4f matrix = pose.pose();
            Vector3f scratch = new Vector3f();
            int count = corners.length;
            float[] transformed = new float[count * 3];
            for (int c = 0; c < count; c++) {
                Vector3f p = corners[c];
                Vector3f t = matrix.transformPosition(p.x() / 16.0F, p.y() / 16.0F, p.z() / 16.0F, scratch);
                transformed[c * 3] = t.x();
                transformed[c * 3 + 1] = t.y();
                transformed[c * 3 + 2] = t.z();
            }
            for (int polygon = 0; polygon < normals.length; polygon++) {
                Vector3f normal = pose.transformNormal(normals[polygon], scratch);
                float nx = normal.x(), ny = normal.y(), nz = normal.z();
                for (int i = starts[polygon], end = starts[polygon + 1]; i < end; i++) {
                    int c = corner[i] * 3;
                    buffer.addVertex(transformed[c], transformed[c + 1], transformed[c + 2], color, u[i], v[i],
                            packedOverlay, packedLight, nx, ny, nz);
                }
            }
        }
    }

    /** The cube's shape, or {@code null} when its fields cannot be read or it has more than 127 distinct corners. */
    @Nullable
    public static Shape of(ModelPart.Cube cube) {
        if (!READY) return null;
        try {
            Object[] polygons = (Object[]) POLYGONS.get(cube);
            List<Vector3f> corners = new ArrayList<>(8);
            Vector3f[] normals = new Vector3f[polygons.length];
            int[] starts = new int[polygons.length + 1];
            int total = 0;
            for (int p = 0; p < polygons.length; p++) {
                starts[p] = total;
                total += ((Object[]) VERTICES.get(polygons[p])).length;
            }
            starts[polygons.length] = total;
            byte[] corner = new byte[total];
            float[] u = new float[total], v = new float[total];
            for (int p = 0, i = 0; p < polygons.length; p++) {
                normals[p] = (Vector3f) NORMAL.get(polygons[p]);
                for (Object vertex : (Object[]) VERTICES.get(polygons[p])) {
                    Vector3f position = (Vector3f) POS.get(vertex);
                    int index = indexOfIdentity(corners, position);
                    if (index < 0) {
                        if (corners.size() == 127) return null;
                        index = corners.size();
                        corners.add(position);
                    }
                    corner[i] = (byte) index;
                    u[i] = U.getFloat(vertex);
                    v[i] = V.getFloat(vertex);
                    i++;
                }
            }
            return new Shape(corners.toArray(new Vector3f[0]), normals, starts, corner, u, v);
        } catch (ReflectiveOperationException | RuntimeException exception) {
            return null;
        }
    }

    private static int indexOfIdentity(List<Vector3f> list, Vector3f value) {
        for (int i = 0; i < list.size(); i++) if (list.get(i) == value) return i;
        return -1;
    }
}
