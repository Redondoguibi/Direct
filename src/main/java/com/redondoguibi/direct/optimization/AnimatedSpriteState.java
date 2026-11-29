package com.redondoguibi.direct.optimization;

/**
 * Added to vanilla's {@code SpriteContents}: whether it animates, its slot in the block atlas
 * tracking index ({@code -1}: not tracked, always animated), the last animation tick in which it
 * was seen, and whether frames were skipped since the last upload.
 */
public interface AnimatedSpriteState {
    boolean direct$animated();

    void direct$setAnimated(boolean animated);

    int direct$trackIndex();

    void direct$setTrackIndex(int index);

    int direct$lastActiveTick();

    void direct$setLastActiveTick(int tick);

    boolean direct$stale();

    void direct$setStale(boolean stale);
}
