package com.redondoguibi.direct.optimization.mixin;

import java.nio.ByteBuffer;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.blaze3d.vertex.VertexBuffer;
import com.redondoguibi.direct.optimization.UnusedGl;

/**
 * DX12-only presentation: the immediate buffers ({@code BufferUploader}, one per vertex format, uploaded before every
 * draw) do not send their vertices and sorted indices to OpenGL; the DX12 mirror copied them from the MeshData at
 * {@code upload} HEAD. Other buffers (sections, mods' buffers drawn several times) still upload; see {@link UnusedGl}.
 */
@Mixin(VertexBuffer.class)
abstract class VertexBufferUnusedGlMixin {
    @WrapOperation(method = {"uploadVertexBuffer", "uploadIndexBuffer(Lcom/mojang/blaze3d/vertex/MeshData$DrawState;Ljava/nio/ByteBuffer;)Lcom/mojang/blaze3d/systems/RenderSystem$AutoStorageIndexBuffer;"},
            at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/systems/RenderSystem;glBufferData(ILjava/nio/ByteBuffer;I)V"))
    private void direct$skipUnusedUpload(int target, ByteBuffer data, int usage, Operation<Void> original,
            @Local(argsOnly = true) MeshData.DrawState drawState) {
        if (UnusedGl.active() && ((VertexFormatImmediateAccessor) drawState.format()).direct$immediateBuffer() == (Object) this) return;
        original.call(target, data, usage);
    }
}
