package com.redondoguibi.direct.optimization.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.redondoguibi.direct.optimization.UnusedGl;

import net.minecraft.client.renderer.ShaderInstance;

/** DX12-only presentation: no program bind or unbind around OpenGL draws that are cancelled; see {@link UnusedGl}. */
@Mixin(ShaderInstance.class)
abstract class ShaderInstanceUnusedGlMixin {
    @Shadow private static int lastProgramId;

    @Inject(method = "apply()V", at = @At("HEAD"))
    private void direct$rebindAfterSkip(CallbackInfo callback) {
        if (UnusedGl.programStale && !UnusedGl.active()) {
            lastProgramId = -1;
            UnusedGl.programStale = false;
        }
    }

    @WrapOperation(method = "apply()V", at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/shaders/ProgramManager;glUseProgram(I)V"))
    private void direct$skipUnusedBind(int program, Operation<Void> original) {
        if (UnusedGl.active()) {
            UnusedGl.programStale = true;
            return;
        }
        original.call(program);
    }

    @WrapOperation(method = "clear()V", at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/shaders/ProgramManager;glUseProgram(I)V"))
    private void direct$skipUnusedUnbind(int program, Operation<Void> original) {
        if (UnusedGl.active()) {
            UnusedGl.programStale = true;
            return;
        }
        original.call(program);
    }
}
