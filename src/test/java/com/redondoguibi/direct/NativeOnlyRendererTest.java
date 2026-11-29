package com.redondoguibi.direct;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Path;
import org.joml.Matrix4f;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;

/**
 * The terrain renderer created for DX12 alone: no D3D11On12 device, no wrapped resources, no OpenGL context at all.
 * It must still render, keep the native depth bridge selected, survive a resize, and leave the next renderer with the
 * OpenGL bridge again.
 */
@Tag("graphics")
@EnabledOnOs(OS.WINDOWS)
class NativeOnlyRendererTest {
    @Test
    void rendersResizesAndShutsDownWithoutD3D11On12OrOpenGl() {
        System.load(Path.of("build/generated/nativeResources/META-INF/native/windows-x86_64/direct_renderer.dll").toAbsolutePath().toString());
        NativeDx12.setOpenGlBridge(false);
        long[] handles;
        try {
            handles = NativeDx12.initializeInterop(32, 32, true, 16, 8, 64);
        } finally {
            NativeDx12.setOpenGlBridge(true);
        }
        try {
            assertNotNull(handles);
            assertTrue(NativeDx12.interopNativeOnly());
            assertEquals(0, handles[0], "no D3D11 device");
            assertEquals(0, handles[1], "no D3D11 color copy");
            assertEquals(0, handles[4], "no D3D11 depth copy");
            assertEquals(0, NativeDx12.acquireColorInteropTarget(), "nothing to register with WGL");
            assertEquals(0, NativeDx12.acquireDepthBridgeTarget(), "nothing to register with WGL");
            assertEquals(0, NativeDx12.acquireWorldOutputTarget(), "nothing to register with WGL");
            NativeDx12.configureColorAlias(false); // no-op: there is no copy target to fall back to
            NativeDx12.configureDirectBridge(false); // no-op: the native bridge stays selected

            ByteBuffer atlas = ByteBuffer.allocateDirect(4 * 4 * 4);
            for (int i = 0; i < 16; i++) atlas.putInt(-1);
            atlas.flip();
            NativeDx12.updateTerrainAtlas(new ByteBuffer[] {atlas}, 4, 4, false, 1);
            ByteBuffer light = ByteBuffer.allocateDirect(1024);
            for (int i = 0; i < 256; i++) light.putInt(-1);
            light.flip();
            NativeDx12.updateLightmap(light);
            ByteBuffer vertices = ByteBuffer.allocateDirect(64).order(ByteOrder.nativeOrder());
            float[][] positions = {{-.75f, -.75f, .25f}, {.75f, -.75f, .25f}, {.75f, .75f, .25f}, {-.75f, .75f, .25f}};
            for (float[] v : positions) {
                for (float axis : v) vertices.putShort((short) Math.round((axis + 16) * 1024));
                vertices.putShort((short) 0xf0f0).putInt(-1).putShort((short) 32768).putShort((short) 32768);
            }
            vertices.flip();
            ByteBuffer indices = ByteBuffer.allocateDirect(24).order(ByteOrder.nativeOrder());
            for (int index : new int[] {0, 1, 2, 2, 3, 0}) indices.putInt(index);
            indices.flip();
            NativeDx12.updateTerrainSection(1, 0, 0, 0, vertices, 4, indices, new int[] {6, 0, 0});
            NativeDx12.setVisibleSections(new long[] {1}, 1, true);
            float[] constants = new float[28];
            new Matrix4f().get(constants);
            constants[20] = 100;
            constants[21] = 200;
            for (int i = 24; i < 28; i++) constants[i] = 1;

            NativeDx12.renderInterop(constants, 0, 0, 0, 256, 0, 0, new float[0], false, true);
            assertTrue(NativeDx12.waitInteropFrame(1));
            assertQuad(32);
            NativeDx12.signalInteropFence(1);

            long[] resized = NativeDx12.resizeInterop(16, 16);
            assertNotNull(resized);
            assertEquals(0, resized[0]);
            assertEquals(0, NativeDx12.acquireDepthBridgeTarget(), "the resized bridge is native as well");
            NativeDx12.renderInterop(constants, 0, 0, 0, 256, 1, 0, new float[0], false, true);
            assertTrue(NativeDx12.waitInteropFrame(2));
            assertQuad(16);
            NativeDx12.signalInteropFence(2);
        } finally {
            NativeDx12.shutdownInterop();
        }

        // The flag applies to one creation only: the next renderer has the OpenGL bridge again.
        long[] bridged = NativeDx12.initializeInterop(16, 16, false, 16, 8, 64);
        try {
            assertFalse(NativeDx12.interopNativeOnly());
            assertNotEquals(0, bridged[0], "the hybrid renderer exposes its D3D11On12 device");
        } finally {
            NativeDx12.shutdownInterop();
        }
    }

    private static void assertQuad(int size) {
        ByteBuffer color = ByteBuffer.allocateDirect(size * size * 4).order(ByteOrder.LITTLE_ENDIAN);
        ByteBuffer depth = ByteBuffer.allocateDirect(size * size * 4).order(ByteOrder.LITTLE_ENDIAN);
        assertTrue(NativeDx12.readInteropTargets(color, depth));
        int center = (size / 2 * size + size / 2) * 4;
        assertEquals(255, Byte.toUnsignedInt(color.get(center)), "white quad in the center");
        assertEquals(.25f, depth.getFloat(center), 1e-5, "quad depth in the center");
        assertEquals(1f, depth.getFloat(0), 1e-5, "cleared depth in the corner");
    }
}
