package com.redondoguibi.direct.optimization.mixin;

import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.sugar.Local;
import com.redondoguibi.direct.optimization.GlTerrain;

import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import net.minecraft.client.Camera;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.LightTexture;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;

/**
 * Draws the solid, cutout-mipped and cutout layers through Direct's GL terrain; vanilla's own loop only runs for the
 * visible sections that path could not take, and skips the ones it drew.
 */
@Mixin(LevelRenderer.class)
abstract class LevelRendererGlTerrainMixin {
    @Shadow @Final private ObjectArrayList<SectionRenderDispatcher.RenderSection> visibleSections;

    @Inject(method = "renderLevel", at = @At("HEAD"))
    private void direct$glTerrainFrame(DeltaTracker deltaTracker, boolean renderBlockOutline, Camera camera,
            GameRenderer gameRenderer, LightTexture lightTexture, Matrix4f frustumMatrix, Matrix4f projectionMatrix,
            CallbackInfo callback) {
        GlTerrain.beginFrame();
    }

    @WrapMethod(method = "renderSectionLayer")
    private void direct$glTerrainLayer(RenderType renderType, double x, double y, double z, Matrix4f frustumMatrix,
            Matrix4f projectionMatrix, Operation<Void> original) {
        int layer = GlTerrain.active() ? GlTerrain.layerIndex(renderType) : -1;
        if (layer < 0) {
            original.call(renderType, x, y, z, frustumMatrix, projectionMatrix);
            return;
        }
        boolean leftovers;
        renderType.setupRenderState();
        try {
            try {
                leftovers = GlTerrain.renderLayer(layer, renderType, visibleSections, x, y, z, frustumMatrix, projectionMatrix);
            } catch (RuntimeException exception) {
                // Vanilla draws the whole layer, now and from here on.
                GlTerrain.endLayer();
                GlTerrain.disable(exception);
                leftovers = true;
            }
            if (!leftovers) {
                // Same public render-stage notification vanilla sends at the end of the layer.
                var renderer = (LevelRenderer) (Object) this;
                net.neoforged.neoforge.client.ClientHooks.dispatchRenderStage(renderType, renderer, frustumMatrix,
                        projectionMatrix, renderer.getTicks(), Minecraft.getInstance().gameRenderer.getMainCamera(),
                        renderer.getFrustum());
            }
        } finally {
            renderType.clearRenderState();
        }
        try {
            if (leftovers) original.call(renderType, x, y, z, frustumMatrix, projectionMatrix);
        } finally {
            GlTerrain.endLayer();
        }
    }

    @ModifyExpressionValue(method = "renderSectionLayer", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/chunk/SectionRenderDispatcher$CompiledSection;isEmpty(Lnet/minecraft/client/renderer/RenderType;)Z"))
    private boolean direct$skipGlTerrainSection(boolean empty, @Local(argsOnly = true) RenderType layer,
            @Local SectionRenderDispatcher.RenderSection section) {
        return empty || GlTerrain.drawn(section.getBuffer(layer));
    }
}
