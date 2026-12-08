package com.redondoguibi.direct.optimization.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import com.redondoguibi.direct.optimization.TranslucentSort;

import net.minecraft.client.renderer.LevelRenderer;

/** Every section is rebuilt after allChanged: the translucent shader check is redone first. */
@Mixin(LevelRenderer.class)
abstract class LevelRendererTranslucentSortMixin {
    @Inject(method = "allChanged", at = @At("HEAD"))
    private void direct$refreshTranslucentSort(CallbackInfo callback) {
        TranslucentSort.refresh();
    }
}
