package com.redondoguibi.direct.optimization.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.platform.GlStateManager;
import com.redondoguibi.direct.optimization.UnusedGl;

/**
 * DX12-only presentation: the OpenGL call of a filter parameter marked by {@link AbstractTextureUnusedGlMixin} is not
 * sent. Only the driver call is skipped: injectors at {@code _texParameter} HEAD (the DX12 mirror) still run.
 */
@Mixin(GlStateManager.class)
abstract class GlStateManagerUnusedGlMixin {
    @WrapOperation(method = "_texParameter(III)V", at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL11;glTexParameteri(III)V"))
    private static void direct$skipUnusedFilter(int target, int name, int value, Operation<Void> original) {
        if (UnusedGl.skipFilter) return;
        original.call(target, name, value);
    }
}
