package com.redondoguibi.direct.optimization.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

import com.redondoguibi.direct.optimization.AnimatedSpriteState;

import net.minecraft.client.renderer.texture.SpriteContents;

/** Per-sprite animation tracking state (see AnimationTracking). Render thread only. */
@Mixin(SpriteContents.class)
abstract class SpriteContentsAnimationMixin implements AnimatedSpriteState {
    @Unique private boolean direct$animated;
    @Unique private int direct$trackIndex = -1;
    @Unique private int direct$lastActiveTick;
    @Unique private boolean direct$stale;

    @Override public boolean direct$animated() { return this.direct$animated; }
    @Override public void direct$setAnimated(boolean animated) { this.direct$animated = animated; }
    @Override public int direct$trackIndex() { return this.direct$trackIndex; }
    @Override public void direct$setTrackIndex(int index) { this.direct$trackIndex = index; }
    @Override public int direct$lastActiveTick() { return this.direct$lastActiveTick; }
    @Override public void direct$setLastActiveTick(int tick) { this.direct$lastActiveTick = tick; }
    @Override public boolean direct$stale() { return this.direct$stale; }
    @Override public void direct$setStale(boolean stale) { this.direct$stale = stale; }
}
