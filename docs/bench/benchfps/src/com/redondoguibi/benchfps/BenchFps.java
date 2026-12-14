package com.redondoguibi.benchfps;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.Locale;

import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.level.GameType;
import net.minecraft.world.phys.Vec3;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.RenderFrameEvent;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.tick.ServerTickEvent;

/**
 * Benchmark-only frame logger, identical for every renderer stack (Direct, Sodium/Iris, vanilla). Not shipped.
 * Counts frames only while a world is shown without a screen, and writes one CSV row per 60 s window to
 * logs/bench-fps.csv: frames, FPS (frames / wall time), frame-time percentiles, the slowest frame, frames over 50 ms
 * and the camera route, and (1.2.0) the integrated server's mean and 95th-percentile tick time in the window. 1.2.1
 * can save screenshots at given seconds ({@code benchfps.screenshots}).
 *
 * <p>{@code -Dbenchfps.route=explore} flies the player (spectator, singleplayer) in a straight line so new chunks keep
 * loading: {@code benchfps.speed} blocks per second (default 11, creative sprint-flying), heading {@code benchfps.yaw}
 * degrees (default -90, towards +X), at height {@code benchfps.y} (default the start height), pitch
 * {@code benchfps.pitch} (default 15, slightly down). The path is a function of the client tick count from the first
 * in-world tick, so every renderer stack sees the same positions in the same order.
 */
@Mod("benchfps")
public final class BenchFps {
    private static final long WINDOW_NANOS = 60_000_000_000L;
    private static final String ROUTE = System.getProperty("benchfps.route", "static");
    private static final boolean EXPLORE = ROUTE.equals("explore");
    private static final double SPEED = Double.parseDouble(System.getProperty("benchfps.speed", "11"));
    private static final float YAW = Float.parseFloat(System.getProperty("benchfps.yaw", "-90"));
    private static final float PITCH = Float.parseFloat(System.getProperty("benchfps.pitch", "15"));
    private final long[] samples = new long[1 << 16];
    // 1.2.1: -Dbenchfps.screenshots=25,30,35 saves the main render target to screenshots/bench-<n>.png that many seconds
    // after the first in-world frame. It works with the window hidden: read back from OpenGL, or from Direct's DX12 copy
    // while DX12 alone draws and shows the frame (OpenGL's target is never drawn then).
    private static final double[] SHOTS = java.util.Arrays.stream(System.getProperty("benchfps.screenshots", "").split(","))
            .map(String::trim).filter(t -> !t.isEmpty()).mapToDouble(Double::parseDouble).toArray();
    private long firstFrame;
    private int shotIndex;
    private int count;
    private long previous;
    private long windowStart;
    private long routeTicks = -1;
    private double startX, startY, startZ;
    // Integrated server tick durations of the current window (server thread writes, render thread reads; guarded by this).
    private final long[] ticks = new long[1 << 14];
    private int tickCount;
    private long tickStart;

    public BenchFps(IEventBus modBus) {
        NeoForge.EVENT_BUS.addListener(this::frame);
        NeoForge.EVENT_BUS.addListener((ServerTickEvent.Pre event) -> tickStart = System.nanoTime());
        NeoForge.EVENT_BUS.addListener((ServerTickEvent.Post event) -> {
            long duration = System.nanoTime() - tickStart;
            synchronized (ticks) {
                if (tickCount < ticks.length) ticks[tickCount++] = duration;
            }
        });
        if (EXPLORE) NeoForge.EVENT_BUS.addListener(this::tick);
    }

    private void tick(ClientTickEvent.Post event) {
        Minecraft minecraft = Minecraft.getInstance();
        LocalPlayer player = minecraft.player;
        if (player == null || minecraft.level == null || minecraft.getSingleplayerServer() == null) {
            routeTicks = -1;
            return;
        }
        if (routeTicks < 0) {
            startX = player.getX();
            startY = Double.parseDouble(System.getProperty("benchfps.y", Double.toString(player.getY())));
            startZ = player.getZ();
            var server = minecraft.getSingleplayerServer();
            var id = player.getUUID();
            server.execute(() -> {
                var serverPlayer = server.getPlayerList().getPlayer(id);
                if (serverPlayer != null) serverPlayer.setGameMode(GameType.SPECTATOR);
            });
            routeTicks = 0;
        }
        if (minecraft.screen != null || minecraft.getOverlay() != null) return; // paused with the counter
        double distance = routeTicks++ * SPEED / 20.0, radians = Math.toRadians(YAW);
        // Set after the player's own tick: the frame interpolates from its tick-start position to this one.
        player.setDeltaMovement(Vec3.ZERO);
        player.setPos(startX - Math.sin(radians) * distance, startY, startZ + Math.cos(radians) * distance);
        player.setYRot(YAW);
        player.setXRot(PITCH);
        player.yRotO = YAW;
        player.xRotO = PITCH;
        player.setYHeadRot(YAW);
    }

    private void frame(RenderFrameEvent.Post event) {
        Minecraft minecraft = Minecraft.getInstance();
        long now = System.nanoTime();
        if (minecraft.level == null || minecraft.screen != null || minecraft.getOverlay() != null) {
            previous = 0;
            windowStart = 0;
            count = 0;
            synchronized (ticks) {
                tickCount = 0;
            }
            return;
        }
        if (firstFrame == 0) firstFrame = now;
        while (shotIndex < SHOTS.length && now - firstFrame >= (long) (SHOTS[shotIndex] * 1e9)) {
            if (!dx12Shot(minecraft, "bench-" + shotIndex + ".png"))
                Screenshot.grab(minecraft.gameDirectory, "bench-" + shotIndex + ".png", minecraft.getMainRenderTarget(), message -> System.out.println("benchfps: GL screenshot: " + message.getString()));
            shotIndex++;
        }
        if (previous != 0 && count < samples.length) samples[count++] = now - previous;
        previous = now;
        if (windowStart == 0) windowStart = now;
        if (now - windowStart < WINDOW_NANOS) return;
        write(minecraft, now - windowStart);
        windowStart = now;
        count = 0;
    }

    private void write(Minecraft minecraft, long elapsed) {
        long[] sorted = Arrays.copyOf(samples, count);
        Arrays.sort(sorted);
        double fps = count * 1e9 / elapsed;
        int over50 = 0;
        for (int i = sorted.length - 1; i >= 0 && sorted[i] > 50_000_000L; i--) over50++;
        long[] tickTimes;
        synchronized (ticks) {
            tickTimes = Arrays.copyOf(ticks, tickCount);
            tickCount = 0;
        }
        Arrays.sort(tickTimes);
        double msptMean = 0;
        for (long t : tickTimes) msptMean += t / 1e6;
        if (tickTimes.length > 0) msptMean /= tickTimes.length;
        var player = minecraft.player;
        String row = String.format(Locale.ROOT, "%s,%d,%.3f,%.3f,%.3f,%.3f,%.3f,%d,%d,%.3f,%.3f,%d,%s,%.0f,%.0f,%d,%.3f,%.3f%n",
                java.time.Instant.now(), count, fps,
                elapsed / 1e6 / Math.max(1, count), percentile(sorted, 0.50), percentile(sorted, 0.95), percentile(sorted, 0.99),
                minecraft.getWindow().getWidth(), minecraft.options.getEffectiveRenderDistance(),
                percentile(sorted, 0.999), sorted.length == 0 ? 0 : sorted[sorted.length - 1] / 1e6, over50, ROUTE,
                player == null ? 0 : player.getX(), player == null ? 0 : player.getZ(),
                tickTimes.length, msptMean, percentile(tickTimes, 0.95));
        try {
            Path file = minecraft.gameDirectory.toPath().resolve("logs").resolve("bench-fps.csv");
            Files.createDirectories(file.getParent());
            if (!Files.exists(file))
                Files.writeString(file, "utc,frames,fps,meanMs,p50Ms,p95Ms,p99Ms,width,renderDistance,p999Ms,maxMs,over50,route,x,z,ticks,msptMean,msptP95\n",
                        StandardCharsets.UTF_8);
            Files.writeString(file, row, StandardCharsets.UTF_8, StandardOpenOption.APPEND);
        } catch (IOException ignored) {
            // A benchmark row lost to IO is visible as a missing line; never disturb the game.
        }
    }

    /** DX12-only presentation: OpenGL's main target is never drawn, so read Direct's DX12 copy of it instead. */
    private static boolean dx12Shot(Minecraft minecraft, String name) {
        try {
            Class<?> shadow = Class.forName("com.redondoguibi.direct.backend.Dx12Shadow");
            if (!shadow.getField("SKIP_GL").getBoolean(null) || !(Boolean) shadow.getMethod("presenting").invoke(null)) return false;
            var target = minecraft.getMainRenderTarget();
            int w = target.width, h = target.height;
            java.nio.ByteBuffer pixels = org.lwjgl.system.MemoryUtil.memAlloc(w * h * 4);
            try {
                shadow.getMethod("readback", int.class, java.nio.ByteBuffer.class).invoke(null, target.getColorTextureId(), pixels);
                try (var image = new com.mojang.blaze3d.platform.NativeImage(w, h, false)) {
                    for (int y = 0; y < h; y++) {
                        int row = (h - 1 - y) * w * 4; // OpenGL rows are bottom-up
                        for (int x = 0; x < w; x++) {
                            int i = row + x * 4;
                            int r = pixels.get(i) & 255, g = pixels.get(i + 1) & 255, b = pixels.get(i + 2) & 255;
                            image.setPixelRGBA(x, y, 0xFF000000 | b << 16 | g << 8 | r);
                        }
                    }
                    Path dir = minecraft.gameDirectory.toPath().resolve("screenshots");
                    Files.createDirectories(dir);
                    image.writeToFile(dir.resolve(name));
                }
            } finally {
                org.lwjgl.system.MemoryUtil.memFree(pixels);
            }
            System.out.println("benchfps: DX12 screenshot " + name);
            return true;
        } catch (ReflectiveOperationException | RuntimeException | IOException | LinkageError e) {
            System.out.println("benchfps: DX12 screenshot " + name + " failed: " + e);
            e.printStackTrace(System.out);
            return false;
        }
    }

    private static double percentile(long[] sorted, double fraction) {
        if (sorted.length == 0) return 0;
        return sorted[Math.min(sorted.length - 1, (int) Math.ceil(fraction * sorted.length) - 1)] / 1e6;
    }
}
