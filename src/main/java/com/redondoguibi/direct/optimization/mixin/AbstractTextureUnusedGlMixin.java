package com.redondoguibi.direct.optimization.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.redondoguibi.direct.optimization.UnusedGl;

import net.minecraft.client.renderer.texture.AbstractTexture;

/** DX12-only presentation: marks the filter parameters of a render type's texture as not sent; see {@link UnusedGl}. */
@Mixin(AbstractTexture.class)
abstract class AbstractTextureUnusedGlMixin {
    @WrapOperation(method = "setFilter(ZZ)V", at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/platform/GlStateManager;_texParameter(III)V"))
    private void direct$markUnusedFilter(int target, int name, int value, Operation<Void> original) {
        if (!UnusedGl.active()) {
            original.call(target, name, value);
            return;
        }
        UnusedGl.skipFilter = true;
        try {
            original.call(target, name, value);
        } finally {
            UnusedGl.skipFilter = false;
        }
    }
}
