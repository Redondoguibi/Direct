package com.redondoguibi.direct.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import com.mojang.blaze3d.platform.Window;
import com.redondoguibi.direct.GpuStageProfiler;

/** Diagnostic, applied only with -Ddirect.gpuProfile=true: frame boundary for GpuStageProfiler. */
@Mixin(Window.class)
abstract class WindowGpuProfileMixin {
    @Inject(method = "updateDisplay", at = @At("HEAD"))
    private void direct$swap(CallbackInfo callback) { GpuStageProfiler.label("swap"); }

    @Inject(method = "updateDisplay", at = @At("RETURN"))
    private void direct$frame(CallbackInfo callback) { GpuStageProfiler.endFrame(); }
}
