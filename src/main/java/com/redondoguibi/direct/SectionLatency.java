package com.redondoguibi.direct;

import java.util.Arrays;

/**
 * D03 baseline: how long a chunk section takes from the change that makes it stale (block edit, chunk data, section
 * recycled by the view area) to the moment its new mesh is in place ({@code setCompiled}, after the uploads), split
 * into block edits by the player and everything else, plus the part after the compile was scheduled.
 *
 * <p>Diagnostics only: the hooks exist with {@code -Ddirect.sectionLatency=true} and log every 20 s. Sections that stay
 * stale while out of view count from the change, so "other" also holds the time a section waited to come into view.
 */
public final class SectionLatency {
    private static final long WINDOW_NANOS = 20_000_000_000L;

    /** One latency series for a window. */
    static final class Series {
        private long[] values = new long[256];
        private int size;

        void add(long nanos) {
            if (size == values.length) values = Arrays.copyOf(values, size * 2);
            values[size++] = nanos;
        }

        int size() { return size; }

        /** Nearest-rank percentile in milliseconds; NaN when empty. Sorts in place. */
        double percentileMillis(double quantile) {
            if (size == 0) return Double.NaN;
            Arrays.sort(values, 0, size);
            int rank = (int) Math.ceil(quantile * size);
            return values[Math.max(0, Math.min(size - 1, rank - 1))] / 1.0e6;
        }

        String summary() {
            if (size == 0) return "n=0";
            return String.format(java.util.Locale.ROOT, "n=%d p50=%.1f p95=%.1f max=%.1f ms", size, percentileMillis(0.5),
                    percentileMillis(0.95), percentileMillis(1.0));
        }

        void clear() { size = 0; }
    }

    private static final Series edits = new Series(), others = new Series(), afterSchedule = new Series();
    private static long windowStart = System.nanoTime();

    private SectionLatency() {}

    /** A section's new mesh is in place: {@code sinceChange} from the first stale-making change, -1 when unknown. */
    public static synchronized void record(boolean edit, long sinceChange, long sinceSchedule) {
        (edit ? edits : others).add(sinceChange);
        if (sinceSchedule >= 0) afterSchedule.add(sinceSchedule);
        long now = System.nanoTime();
        if (now - windowStart < WINDOW_NANOS) return;
        windowStart = now;
        Direct.LOGGER.info("Direct section latency (20 s): edits {} | other changes {} | after scheduling {}", edits.summary(),
                others.summary(), afterSchedule.summary());
        edits.clear();
        others.clear();
        afterSchedule.clear();
    }
}
