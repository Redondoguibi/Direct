package com.redondoguibi.direct.backend;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Path;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.lwjgl.system.MemoryUtil;

/**
 * DX12 alone while OpenGL presents: texture uploads are still mirrored, and each frame ends with idleFrame (a submit
 * without a CPU wait) instead of a present. More frames than the backend has slots must pass, and the last upload must
 * be in the DX12 texture when DX12 takes over.
 */
@Tag("graphics")
@EnabledOnOs(OS.WINDOWS)
class BackendIdleFrameTest {
    private static final int GL_RGBA = 6408, GL_RGBA8 = 32856, SIZE = 16;

    @Test
    void mirroredUploadsReachTheTextureWithoutPresenting() {
        System.load(Path.of("build/generated/nativeResources/META-INF/native/windows-x86_64/direct_renderer.dll").toAbsolutePath().toString());
        Dx12BackendNative.create(false, false);
        ByteBuffer pixels = MemoryUtil.memAlloc(SIZE * SIZE * 4).order(ByteOrder.LITTLE_ENDIAN);
        ByteBuffer out = ByteBuffer.allocateDirect(SIZE * SIZE * 4).order(ByteOrder.LITTLE_ENDIAN);
        try {
            Dx12BackendNative.textureImage(1, 0, GL_RGBA8, SIZE, SIZE);
            Dx12BackendNative.attach(1, 0, 1);
            for (int frame = 1; frame <= 8; frame++) {
                for (int i = 0; i < SIZE * SIZE; i++) pixels.putInt(i * 4, 0xff000000 | frame << 16 | i);
                Dx12BackendNative.textureSubImage(1, 0, 0, 0, SIZE, SIZE, GL_RGBA, MemoryUtil.memAddress(pixels), SIZE, 0, 0, 4);
                Dx12BackendNative.idleFrame();
            }
            Dx12BackendNative.readback(1, out);
            for (int i = 0; i < SIZE * SIZE; i++)
                assertEquals(0xff000000 | 8 << 16 | i, out.getInt(i * 4), "texel " + i + " holds the last upload");
            assertEquals("", Dx12BackendNative.messages());
        } finally {
            MemoryUtil.memFree(pixels);
            Dx12BackendNative.destroy();
        }
    }
}
