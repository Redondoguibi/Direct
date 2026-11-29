package com.redondoguibi.direct.optimization;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.lwjgl.system.MemoryUtil;

/** Sprite lookup, UV scanning and the upload decision of AnimationTracking, without Minecraft running. */
class AnimationTrackingTest {
    private static final class State implements AnimatedSpriteState {
        boolean animated = true, stale;
        int trackIndex = -1, lastActive;
        @Override public boolean direct$animated() { return animated; }
        @Override public void direct$setAnimated(boolean animated) { this.animated = animated; }
        @Override public int direct$trackIndex() { return trackIndex; }
        @Override public void direct$setTrackIndex(int index) { trackIndex = index; }
        @Override public int direct$lastActiveTick() { return lastActive; }
        @Override public void direct$setLastActiveTick(int tick) { lastActive = tick; }
        @Override public boolean direct$stale() { return stale; }
        @Override public void direct$setStale(boolean stale) { this.stale = stale; }
    }

    /** Two animated sprites of 16x16 in a 256x256 atlas, adjacent to each other. */
    private static AnimationTracking.Index twoSprites(State a, State b) {
        float s = 16f / 256f;
        return AnimationTracking.testIndex(new AnimatedSpriteState[]{a, b},
                new float[]{0, s}, new float[]{s, 2 * s}, new float[]{0, 0}, new float[]{s, s});
    }

    @Test
    void findsTheSpriteContainingAPoint() {
        var index = twoSprites(new State(), new State());
        float s = 16f / 256f;
        assertEquals(0, index.find(s / 2, s / 2));
        assertEquals(1, index.find(1.5f * s, s / 2));
        assertEquals(-1, index.find(2.5f * s, s / 2), "a static sprite next to them");
        assertEquals(-1, index.find(s / 2, 1.5f * s));
        assertEquals(-1, index.find(-0.1f, 0.5f));
        assertEquals(-1, index.find(Float.NaN, 0.5f));
        assertEquals(1, index.find(s, 0.0f), "the shared edge belongs to the right/lower sprite (half-open)");
    }

    @Test
    void quadCentroidsSelectSpritesEvenWhenCornersTouchANeighbour() {
        var index = twoSprites(new State(), new State());
        float s = 16f / 256f;
        // One quad over sprite 0 whose corners lie exactly on its borders (u = 0 .. s), stride 8 bytes (u, v).
        float[][] uvs = {{0, 0}, {0, s}, {s, s}, {s, 0}, {2.2f * s, 0.1f * s}, {2.3f * s, 0.1f * s}, {2.3f * s, 0.2f * s}, {2.2f * s, 0.2f * s}};
        long memory = MemoryUtil.nmemAlloc(uvs.length * 8L);
        try {
            for (int i = 0; i < uvs.length; i++) {
                MemoryUtil.memPutFloat(memory + i * 8L, uvs[i][0]);
                MemoryUtil.memPutFloat(memory + i * 8L + 4, uvs[i][1]);
            }
            boolean[] seen = new boolean[2];
            assertEquals(1, AnimationTracking.scan(memory, 8, uvs.length, 4, index, seen));
            assertTrue(seen[0]);
            assertFalse(seen[1], "corner u = s touches sprite 1 but the quad is sprite 0's");
            // Already-seen sprites are not counted twice.
            assertEquals(0, AnimationTracking.scan(memory, 8, 4, 4, index, seen));
            // An incomplete trailing primitive is ignored instead of read past the end.
            boolean[] fresh = new boolean[2];
            assertEquals(0, AnimationTracking.scan(memory, 8, 3, 4, index, fresh));
        } finally {
            MemoryUtil.nmemFree(memory);
        }
    }

    @Test
    void trackedSpritesAnimateOnlyAfterBeingSeen() {
        State seen = new State(), hidden = new State(), untracked = new State();
        twoSprites(seen, hidden);
        int now = AnimationTracking.tick();
        seen.lastActive = now;
        hidden.lastActive = now;
        AnimationTracking.testTick(); // next tick: both were active during the previous one
        assertTrue(AnimationTracking.shouldAnimate(seen));
        assertTrue(AnimationTracking.shouldAnimate(hidden));
        seen.lastActive = AnimationTracking.tick();
        AnimationTracking.testTick();
        assertTrue(AnimationTracking.shouldAnimate(seen));
        assertFalse(AnimationTracking.shouldAnimate(hidden), "not seen for two ticks");
        assertTrue(AnimationTracking.shouldAnimate(untracked), "sprites outside the index always animate");
        // A state left over from a previous atlas no longer matches its slot: never frozen.
        twoSprites(new State(), new State());
        assertTrue(AnimationTracking.shouldAnimate(hidden));
    }
}
