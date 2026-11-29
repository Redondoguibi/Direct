package com.redondoguibi.direct.optimization.mixin;

import org.spongepowered.asm.mixin.Mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.redondoguibi.direct.optimization.GuiItemQuads;

import net.minecraft.client.DeltaTracker;
import net.minecraft.client.renderer.GameRenderer;

/** Marks world rendering, where GUI-context items may be drawn in 3D (displays, mod frames). */
@Mixin(GameRenderer.class)
abstract class GameRendererLevelScopeMixin {
    @WrapMethod(method = "renderLevel(Lnet/minecraft/client/DeltaTracker;)V")
    private void direct$levelScope(DeltaTracker deltaTracker, Operation<Void> original) {
        GuiItemQuads.enterLevel();
        try {
            original.call(deltaTracker);
        } finally {
            GuiItemQuads.exitLevel();
        }
    }
}
