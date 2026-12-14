package com.redondoguibi.direct.optimization.mixin;

import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.sugar.Local;
import com.redondoguibi.direct.optimization.FogOcclusion;

import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;

/**
 * Sodium's fog occlusion in vanilla's section loop (all layers it draws, translucent and tripwire included): a section
 * entirely past the end of an opaque fog is treated as empty for the layer. See {@link FogOcclusion}.
 */
@Mixin(LevelRenderer.class)
abstract class LevelRendererFogOcclusionMixin {
    @Inject(method = "renderSectionLayer", at = @At("HEAD"))
    private void direct$fogLayer(RenderType renderType, double x, double y, double z, Matrix4f frustumMatrix,
            Matrix4f projectionMatrix, CallbackInfo callback) {
        FogOcclusion.beginVanillaLayer(renderType, x, y, z);
    }

    @ModifyExpressionValue(method = "renderSectionLayer", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/chunk/SectionRenderDispatcher$CompiledSection;isEmpty(Lnet/minecraft/client/renderer/RenderType;)Z"))
    private boolean direct$skipFoggedSection(boolean empty, @Local SectionRenderDispatcher.RenderSection section) {
        return empty || FogOcclusion.hidesVanilla(section);
    }
}
