package com.redondoguibi.direct.optimization.mixin;

import java.nio.FloatBuffer;
import java.nio.IntBuffer;

import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import com.mojang.blaze3d.shaders.Uniform;
import com.redondoguibi.direct.optimization.BatchedDrawState;

/**
 * Batched windows ({@link BatchedDrawState}): the value a uniform last sent from {@code ShaderInstance.apply} inside a
 * window, so a draw of the same program in the same window can skip sending it again. Any other upload (a chunk
 * offset, a post effect, another mod) forgets it.
 */
@Mixin(Uniform.class)
abstract class UniformBatchedStateMixin implements BatchedDrawState.SentUniform {
    @Shadow private int location;
    @Shadow @Final private int count;
    @Shadow @Final private IntBuffer intValues;
    @Shadow @Final private FloatBuffer floatValues;
    @Unique private int direct$window;
    @Unique private int direct$sentLocation;
    @Unique private int[] direct$sent;

    @Inject(method = "upload()V", at = @At("HEAD"))
    private void direct$forget(CallbackInfo ci) {
        direct$window = 0;
    }

    @Override
    public boolean direct$sentInWindow(int window) {
        return window != 0 && direct$window == window && direct$sentLocation == location
                && BatchedDrawState.sameValues(intValues, floatValues, count, direct$sent);
    }

    @Override
    public void direct$markSent(int window) {
        direct$sent = BatchedDrawState.copyValues(intValues, floatValues, count, direct$sent);
        direct$sentLocation = location;
        direct$window = window;
    }
}
