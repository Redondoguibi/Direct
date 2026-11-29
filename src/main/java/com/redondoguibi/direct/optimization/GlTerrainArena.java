package com.redondoguibi.direct.optimization;

import java.util.Map;
import java.util.TreeMap;

import it.unimi.dsi.fastutil.longs.LongRBTreeSet;
import it.unimi.dsi.fastutil.longs.LongSortedSet;

/**
 * Best-fit range allocator over one GPU buffer, in whole vertices (so an offset is directly a base vertex).
 * Free ranges are kept coalesced and indexed both by start (for merging) and by size (for the fit), so an allocation
 * or release costs O(log n) in the number of free ranges. With first-fit over the start-ordered map the render thread
 * walked every fragment smaller than the request: in an exploration simulation (sliding 25x25-column window, random
 * rebuilds) it reached ~6,300 fragments and ~25 us per operation; best-fit stayed at ~3,400 fragments and ~0.8 us,
 * with the same number of buffer growths. Ties go to the lowest offset. Pure bookkeeping: the GL buffer itself
 * belongs to {@link GlTerrain}.
 */
final class GlTerrainArena {
    private final TreeMap<Integer, Integer> free = new TreeMap<>();
    /** {@code size << 32 | start} of every free range. */
    private final LongRBTreeSet bySize = new LongRBTreeSet();
    private int capacity;
    private long used;

    GlTerrainArena(int capacity) {
        this.capacity = capacity;
        if (capacity > 0) add(0, capacity);
    }

    int capacity() { return capacity; }
    long used() { return used; }

    private static long sizeKey(int start, int length) { return (long) length << 32 | start; }

    private void add(int start, int length) {
        free.put(start, length);
        bySize.add(sizeKey(start, length));
    }

    private void remove(int start, int length) {
        free.remove(start);
        bySize.remove(sizeKey(start, length));
    }

    /** @return the first vertex of the smallest free range that holds {@code size}, or -1 */
    int allocate(int size) {
        if (size <= 0) throw new IllegalArgumentException("size " + size);
        LongSortedSet fitting = bySize.tailSet((long) size << 32);
        if (fitting.isEmpty()) return -1;
        long fit = fitting.firstLong();
        int start = (int) fit, length = (int) (fit >>> 32);
        remove(start, length);
        if (length > size) add(start + size, length - size);
        used += size;
        return start;
    }

    void release(int start, int size) {
        if (size <= 0 || start < 0 || start + size > capacity) throw new IllegalArgumentException(start + "+" + size);
        int end = start + size;
        Map.Entry<Integer, Integer> before = free.floorEntry(start);
        if (before != null && before.getKey() + before.getValue() > start) throw new IllegalStateException("double free at " + start);
        Integer next = free.ceilingKey(start);
        if (next != null && next < end) throw new IllegalStateException("double free at " + next);
        used -= size;
        Integer after = free.get(end);
        if (after != null) {
            remove(end, after);
            end += after;
        }
        if (before != null && before.getKey() + before.getValue() == start) {
            start = before.getKey();
            remove(start, before.getValue());
        }
        add(start, end - start);
    }

    /** The buffer was enlarged to {@code newCapacity}; contents (and every allocation) keep their offsets. */
    void grow(int newCapacity) {
        if (newCapacity <= capacity) return;
        int oldCapacity = capacity;
        capacity = newCapacity;
        Map.Entry<Integer, Integer> last = free.lastEntry();
        if (last != null && last.getKey() + last.getValue() == oldCapacity) {
            remove(last.getKey(), last.getValue());
            add(last.getKey(), newCapacity - last.getKey());
        } else {
            add(oldCapacity, newCapacity - oldCapacity);
        }
    }

    int freeRanges() { return free.size(); }

    /** Size of the largest free range (0 when full), for the diagnostics. */
    int largestFreeRange() { return bySize.isEmpty() ? 0 : (int) (bySize.lastLong() >>> 32); }
}
