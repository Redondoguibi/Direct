package com.redondoguibi.benchfps;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.Locale;

import net.minecraft.client.Minecraft;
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
 * and the camera route, and (1.2.0) the integrated server's mean and 95th-percentile tick time in the window.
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

    private static double percentile(long[] sorted, double fraction) {
        if (sorted.length == 0) return 0;
        return sorted[Math.min(sorted.length - 1, (int) Math.ceil(fraction * sorted.length) - 1)] / 1e6;
    }
}
