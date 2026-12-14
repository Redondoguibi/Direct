package com.redondoguibi.direct.optimization.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import com.mojang.blaze3d.shaders.Uniform;
import com.redondoguibi.direct.optimization.UnusedGl;

/**
 * DX12-only presentation: uniform values are not sent to OpenGL (the DX12 mirror packs them from their CPU buffers);
 * see {@link UnusedGl}. Only the OpenGL call is skipped: {@code upload()} itself, and any injector on it, still runs.
 */
@Mixin(Uniform.class)
abstract class UniformUnusedGlMixin {
    @Inject(method = {"uploadAsInteger()V", "uploadAsFloat()V", "uploadAsMatrix()V"}, at = @At("HEAD"), cancellable = true)
    private void direct$skipUnusedValues(CallbackInfo callback) {
        if (UnusedGl.active()) callback.cancel();
    }

    @Inject(method = "uploadInteger(II)V", at = @At("HEAD"), cancellable = true)
    private static void direct$skipUnusedSampler(int location, int value, CallbackInfo callback) {
        if (UnusedGl.active()) callback.cancel();
    }
}
