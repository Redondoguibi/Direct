package com.redondoguibi.direct.optimization.mixin;

import java.util.List;

import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.shaders.Uniform;
import com.redondoguibi.direct.optimization.BatchedDrawState;

import net.minecraft.client.renderer.ShaderInstance;

/**
 * Batched windows ({@link BatchedDrawState}): {@code clear} waits for the end of the window, and {@code apply} skips
 * the uniforms and sampler units the program already holds from an earlier draw of the same window. Outside a window
 * every call runs as in vanilla.
 */
@Mixin(ShaderInstance.class)
abstract class ShaderInstanceBatchedStateMixin implements BatchedDrawState.HeldShader {
    @Shadow @Final private List<String> samplerNames;
    @Unique private int[] direct$units;

    @Shadow
    public abstract void clear();

    @Override
    public void direct$clearNow() {
        clear();
    }

    @Inject(method = "clear()V", at = @At("HEAD"), cancellable = true)
    private void direct$holdClear(CallbackInfo ci) {
        if (BatchedDrawState.holdClear(this)) ci.cancel();
    }

    @WrapOperation(method = "apply()V", at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/shaders/Uniform;upload()V"))
    private void direct$uploadChanged(Uniform uniform, Operation<Void> original) {
        BatchedDrawState.SentUniform sent = (BatchedDrawState.SentUniform) uniform;
        if (!BatchedDrawState.uploadNeeded(sent)) return;
        original.call(uniform);
        BatchedDrawState.uploaded(sent);
    }

    @WrapOperation(method = "apply()V", at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/shaders/Uniform;uploadInteger(II)V"))
    private void direct$unitOnce(int location, int value, Operation<Void> original) {
        if (BatchedDrawState.window() != 0) {
            if (direct$units == null) direct$units = new int[1 + 2 * Math.max(1, samplerNames.size())];
            if (BatchedDrawState.unitSent(direct$units, location, value)) return;
        }
        original.call(location, value);
    }
}
