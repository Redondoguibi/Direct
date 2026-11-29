package com.redondoguibi.direct;

import java.nio.file.Files;
import java.nio.file.Path;

import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;

/**
 * Diagnostic only ({@code -Ddirect.capture.dir=<folder>}): freezes the world into a repeatable scene and saves the
 * final image of a few frames, to compare renderer modes pixel by pixel. {@code direct.capture.setupSeconds} after the
 * world joins (default 90) it sets noon, stops the daylight cycle and weather, removes every entity but the player and
 * fixes the camera; {@code direct.capture.settleSeconds} later (default 15) it writes capture-0..2.png, one per second.
 */
public final class GameCapture {
    private static final String DIR = System.getProperty("direct.capture.dir");
    public static final boolean ENABLED = DIR != null && !DIR.isBlank();
    private static final long SETUP = Long.getLong("direct.capture.setupSeconds", 90) * 1_000_000_000L;
    private static final long SETTLE = Long.getLong("direct.capture.settleSeconds", 15) * 1_000_000_000L;
    private static long joined, lastCapture;
    private static boolean setUp;
    private static int captured;

    private GameCapture() {}

    /** Window.updateDisplay HEAD: the main target holds the finished frame. */
    public static void frame() {
        var mc = Minecraft.getInstance();
        if (mc.level == null || mc.player == null || captured >= 3) return;
        long now = System.nanoTime();
        if (joined == 0) joined = now;
        if (!setUp && now - joined >= SETUP) {
            var server = mc.getSingleplayerServer();
            if (server == null) return;
            for (String command : new String[] {"time set 6000", "gamerule doDaylightCycle false", "weather clear",
                    "gamerule doWeatherCycle false", "gamerule doMobSpawning false", "kill @e[type=!player]"}) {
                server.execute(() -> server.getCommands().performPrefixedCommand(server.createCommandSourceStack(), command));
            }
            setUp = true;
            Direct.LOGGER.info("Direct capture: scene frozen, capturing in {} s", SETTLE / 1_000_000_000L);
        }
        if (setUp) {
            mc.player.setYRot(30f);
            mc.player.yRotO = 30f;
            mc.player.setXRot(10f);
            mc.player.xRotO = 10f;
        }
        if (!setUp || now - joined < SETUP + SETTLE || now - lastCapture < 1_000_000_000L) return;
        lastCapture = now;
        try {
            Path dir = Path.of(DIR);
            Files.createDirectories(dir);
            // The window's back buffer, as it will be shown: shader packs may draw their last stage there.
            var window = mc.getWindow();
            int width = window.getWidth(), height = window.getHeight();
            int previous = org.lwjgl.opengl.GL11.glGetInteger(org.lwjgl.opengl.GL30.GL_READ_FRAMEBUFFER_BINDING);
            var pixels = org.lwjgl.system.MemoryUtil.memAlloc(width * height * 4);
            try {
                boolean dx12 = com.redondoguibi.direct.backend.Dx12Shadow.SKIP_GL
                        && com.redondoguibi.direct.backend.Dx12Shadow.presenting();
                if (dx12) {
                    // DX12 alone draws the frame: its copy of the main target is what DXGI shows.
                    com.redondoguibi.direct.backend.Dx12Shadow.readback(mc.getMainRenderTarget().getColorTextureId(), pixels);
                } else {
                    org.lwjgl.opengl.GL30.glBindFramebuffer(org.lwjgl.opengl.GL30.GL_READ_FRAMEBUFFER, 0);
                    org.lwjgl.opengl.GL11.glReadBuffer(org.lwjgl.opengl.GL11.GL_BACK);
                    org.lwjgl.opengl.GL11.glPixelStorei(org.lwjgl.opengl.GL11.GL_PACK_ALIGNMENT, 4);
                    org.lwjgl.opengl.GL11.glReadPixels(0, 0, width, height, org.lwjgl.opengl.GL11.GL_RGBA,
                            org.lwjgl.opengl.GL11.GL_UNSIGNED_BYTE, pixels);
                    org.lwjgl.opengl.GL30.glBindFramebuffer(org.lwjgl.opengl.GL30.GL_READ_FRAMEBUFFER, previous);
                }
                var image = new java.awt.image.BufferedImage(width, height, java.awt.image.BufferedImage.TYPE_INT_RGB);
                for (int y = 0; y < height; y++) {
                    int row = (height - 1 - y) * width * 4; // OpenGL rows are bottom-up
                    for (int x = 0; x < width; x++) {
                        int i = row + x * 4;
                        image.setRGB(x, y, (pixels.get(i) & 255) << 16 | (pixels.get(i + 1) & 255) << 8 | pixels.get(i + 2) & 255);
                    }
                }
                javax.imageio.ImageIO.write(image, "png", dir.resolve("capture-" + captured + ".png").toFile());
            } finally {
                org.lwjgl.system.MemoryUtil.memFree(pixels);
            }
            if (!com.redondoguibi.direct.backend.Dx12Shadow.SKIP_GL) {
                try (var image = Screenshot.takeScreenshot(mc.getMainRenderTarget())) {
                    image.writeToFile(dir.resolve("main-" + captured + ".png"));
                }
            }
            Direct.LOGGER.info("Direct capture: wrote capture-{}.png", captured);
        } catch (Exception exception) {
            Direct.LOGGER.error("Direct capture failed", exception);
        }
        captured++;
    }
}
