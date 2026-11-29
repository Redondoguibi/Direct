package com.redondoguibi.direct.optimization.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import com.mojang.blaze3d.vertex.BufferUploader;
import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.blaze3d.vertex.VertexBuffer;
import com.redondoguibi.direct.optimization.AnimationTracking;

/**
 * Every immediate draw (render types, Tesselator users, GUI) passes through this upload; on the
 * frame after an animation tick, draws sampling the block atlas mark the animated sprites they use.
 */
@Mixin(BufferUploader.class)
abstract class BufferUploaderAnimationMixin {
    @Inject(method = "upload(Lcom/mojang/blaze3d/vertex/MeshData;)Lcom/mojang/blaze3d/vertex/VertexBuffer;", at = @At("HEAD"))
    private static void direct$markImmediateSprites(MeshData meshData, CallbackInfoReturnable<VertexBuffer> callback) {
        AnimationTracking.onImmediateUpload(meshData);
    }
}
