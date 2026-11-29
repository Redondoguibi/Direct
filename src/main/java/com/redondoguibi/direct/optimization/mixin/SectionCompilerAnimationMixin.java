package com.redondoguibi.direct.optimization.mixin;

import java.util.List;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import com.mojang.blaze3d.vertex.VertexSorting;
import com.redondoguibi.direct.optimization.AnimationTracking;

import net.minecraft.client.renderer.SectionBufferBuilderPack;
import net.minecraft.client.renderer.chunk.RenderChunkRegion;
import net.minecraft.client.renderer.chunk.SectionCompiler;
import net.minecraft.core.SectionPos;
import net.neoforged.neoforge.client.event.AddSectionGeometryEvent;

/** Records the animated sprites a meshed section uses, before vanilla hands the meshes to the uploader. */
@Mixin(SectionCompiler.class)
abstract class SectionCompilerAnimationMixin {
    @Inject(method = "compile(Lnet/minecraft/core/SectionPos;Lnet/minecraft/client/renderer/chunk/RenderChunkRegion;"
            + "Lcom/mojang/blaze3d/vertex/VertexSorting;Lnet/minecraft/client/renderer/SectionBufferBuilderPack;"
            + "Ljava/util/List;)Lnet/minecraft/client/renderer/chunk/SectionCompiler$Results;", at = @At("RETURN"))
    private void direct$recordAnimatedSprites(SectionPos sectionPos, RenderChunkRegion region, VertexSorting sorting,
            SectionBufferBuilderPack buffers, List<AddSectionGeometryEvent.AdditionalSectionRenderer> additionalRenderers,
            CallbackInfoReturnable<SectionCompiler.Results> callback) {
        SectionCompiler.Results results = callback.getReturnValue();
        if (results != null) AnimationTracking.recordSection(sectionPos, results.renderedLayers.values());
    }
}
