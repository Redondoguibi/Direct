package com.redondoguibi.direct.optimization.mixin;

import java.util.List;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import com.redondoguibi.direct.optimization.AnimatedSpriteState;
import com.redondoguibi.direct.optimization.AnimationTracking;

import net.minecraft.client.renderer.texture.SpriteContents;

/**
 * Sodium animations.tracking: an animated block-atlas sprite nobody saw in the last tick advances
 * its frame counters exactly like vanilla's {@code tickAndUpload} but uploads nothing (no
 * {@code glTexSubImage2D} per mip level, no interpolation blend, no DX12 mirror copy). When it is
 * seen again, its current frame is uploaded first, then vanilla's tick runs normally.
 */
@Mixin(targets = "net.minecraft.client.renderer.texture.SpriteContents$Ticker")
abstract class SpriteTickerMixin {
    @Shadow int frame;
    @Shadow int subFrame;

    @Unique private AnimatedSpriteState direct$state;
    @Unique private AnimatedTextureAccessor direct$animation;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void direct$track(SpriteContents contents, @Coerce Object animation, @Coerce Object interpolation,
            CallbackInfo callback) {
        this.direct$state = (AnimatedSpriteState) contents;
        this.direct$animation = (AnimatedTextureAccessor) animation;
        this.direct$state.direct$setAnimated(true);
    }

    @Inject(method = "tickAndUpload(II)V", at = @At("HEAD"), cancellable = true)
    private void direct$skipInvisible(int x, int y, CallbackInfo callback) {
        AnimatedSpriteState state = this.direct$state;
        if (state == null || this.direct$animation == null) return;
        List<?> frames = this.direct$animation.direct$frames();
        if (frames.isEmpty()) return;
        if (!AnimationTracking.shouldAnimate(state)) {
            // Vanilla's counter update without the uploads.
            this.subFrame++;
            if (this.subFrame >= ((FrameInfoAccessor) frames.get(this.frame)).direct$time()) {
                this.frame = (this.frame + 1) % frames.size();
                this.subFrame = 0;
            }
            state.direct$setStale(true);
            callback.cancel();
            return;
        }
        if (state.direct$stale()) {
            state.direct$setStale(false);
            this.direct$animation.direct$uploadFrame(x, y, ((FrameInfoAccessor) frames.get(this.frame)).direct$index());
        }
    }
}
