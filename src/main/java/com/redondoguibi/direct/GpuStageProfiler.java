package com.redondoguibi.direct;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL33;

import com.mojang.blaze3d.systems.RenderSystem;

/**
 * Diagnostic only ({@code -Ddirect.gpuProfile=true}): GPU time of every vanilla profiler section on the render thread,
 * from OpenGL timestamp queries placed at each push/pop. Time between two consecutive marks is charged to the profiler
 * path that was current between them, so the numbers are exclusive. Results are read four frames later (no stalls) and
 * logged every ten seconds.
 */
public final class GpuStageProfiler {
    public static final boolean ENABLED = Boolean.getBoolean("direct.gpuProfile");
    private static final int FRAMES = 4, MARKS = 512;
    private static final long LOG_NANOS = 10_000_000_000L;

    private static final int[][] queries = new int[FRAMES][];
    private static final String[][] labels = new String[FRAMES][MARKS];
    private static final int[] counts = new int[FRAMES];
    private static final boolean[] pending = new boolean[FRAMES];
    private static final List<String> path = new ArrayList<>();
    private static final Map<String, long[]> totals = new HashMap<>();
    private static String current = "frame";
    private static int frame;
    private static long frames, lastLog = System.nanoTime();

    private GpuStageProfiler() {}

    public static void push(String name) {
        if (!RenderSystem.isOnRenderThread()) return;
        path.add(name);
        mark();
    }

    public static void pop() {
        if (!RenderSystem.isOnRenderThread()) return;
        if (!path.isEmpty()) path.remove(path.size() - 1);
        mark();
    }

    public static void popPush(String name) {
        if (!RenderSystem.isOnRenderThread()) return;
        if (!path.isEmpty()) path.remove(path.size() - 1);
        path.add(name);
        mark();
    }

    /** Named point outside the profiler tree (for example the buffer swap). */
    public static void label(String name) {
        if (!RenderSystem.isOnRenderThread()) return;
        place(name);
    }

    private static void mark() {
        place(path.isEmpty() ? "frame" : String.join("/", path));
    }

    private static void place(String next) {
        if (queries[frame] == null) {
            queries[frame] = new int[MARKS];
            GL15.glGenQueries(queries[frame]);
        }
        int n = counts[frame];
        if (n >= MARKS) return;
        GL33.glQueryCounter(queries[frame][n], GL33.GL_TIMESTAMP);
        labels[frame][n] = current;
        counts[frame] = n + 1;
        current = next;
    }

    /** After the buffer swap: closes this frame and collects the oldest one. */
    public static void endFrame() {
        if (!RenderSystem.isOnRenderThread()) return;
        place("frame");
        pending[frame] = true;
        frame = (frame + 1) % FRAMES;
        if (pending[frame]) collect(frame);
        counts[frame] = 0;
        path.clear();
        current = "frame";
        long now = System.nanoTime();
        if (now - lastLog >= LOG_NANOS) {
            log();
            lastLog = now;
        }
    }

    private static void collect(int slot) {
        pending[slot] = false;
        int n = counts[slot];
        if (n < 2) return;
        long previous = GL33.glGetQueryObjecti64(queries[slot][0], GL15.GL_QUERY_RESULT);
        long first = previous;
        for (int i = 1; i < n; i++) {
            long time = GL33.glGetQueryObjecti64(queries[slot][i], GL15.GL_QUERY_RESULT);
            // Mark i closes the interval labelled by mark i (the label current before it was placed).
            long[] total = totals.computeIfAbsent(labels[slot][i], key -> new long[1]);
            total[0] += Math.max(0, time - previous);
            previous = time;
        }
        totals.computeIfAbsent("<frame total>", key -> new long[1])[0] += previous - first;
        frames++;
    }

    private static void log() {
        if (frames == 0) return;
        var entries = new ArrayList<>(totals.entrySet());
        entries.sort((a, b) -> Long.compare(b.getValue()[0], a.getValue()[0]));
        var line = new StringBuilder("Direct GPU stages over ").append(frames).append(" frames (ms/frame):");
        for (var entry : entries) {
            double ms = entry.getValue()[0] / 1e6 / frames;
            if (ms < 0.01) continue;
            line.append(String.format(java.util.Locale.ROOT, " %s=%.3f", entry.getKey(), ms));
        }
        Direct.LOGGER.info(line.toString());
        totals.clear();
        frames = 0;
    }
}
