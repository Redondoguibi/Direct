package com.redondoguibi.direct.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import com.mojang.blaze3d.platform.Window;
import com.redondoguibi.direct.GameCapture;

/** Diagnostic, applied only with -Ddirect.capture.dir: GameCapture reads the finished frame before the swap. */
@Mixin(Window.class)
abstract class WindowCaptureMixin {
    @Inject(method = "updateDisplay", at = @At("HEAD"))
    private void direct$capture(CallbackInfo callback) { GameCapture.frame(); }
}
