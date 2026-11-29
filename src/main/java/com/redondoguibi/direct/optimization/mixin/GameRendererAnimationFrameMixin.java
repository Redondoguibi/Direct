package com.redondoguibi.direct.optimization.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import com.redondoguibi.direct.optimization.AnimationTracking;

import net.minecraft.client.DeltaTracker;
import net.minecraft.client.renderer.GameRenderer;

/** Closes the immediate-draw scan window at the end of the frame that followed an animation tick. */
@Mixin(GameRenderer.class)
abstract class GameRendererAnimationFrameMixin {
    @Inject(method = "render(Lnet/minecraft/client/DeltaTracker;Z)V", at = @At("RETURN"))
    private void direct$endAnimationScan(DeltaTracker deltaTracker, boolean renderLevel, CallbackInfo callback) {
        AnimationTracking.endFrame();
    }
}
