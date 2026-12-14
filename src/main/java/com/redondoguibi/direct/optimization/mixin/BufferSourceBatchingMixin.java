package com.redondoguibi.direct.optimization.mixin;

import java.util.SequencedMap;

import javax.annotation.Nullable;

import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.redondoguibi.direct.optimization.EntityBatching;

import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;

/**
 * Iris-style batching of the level's main buffer source during the entity and block-entity pass (see
 * {@link EntityBatching}). Fixed-buffer types (block sheets, glints, crumbling) stay with vanilla, which already defers
 * them; every vanilla draw (any {@code endBatch} or {@code endLastBatch}) first draws what was batched before it.
 */
@Mixin(MultiBufferSource.BufferSource.class)
abstract class BufferSourceBatchingMixin {
    @Shadow @Final protected SequencedMap<RenderType, ByteBufferBuilder> fixedBuffers;
    @Shadow @Nullable protected RenderType lastSharedType;

    @Inject(method = "getBuffer", at = @At("HEAD"), cancellable = true)
    private void direct$batchedBuffer(RenderType renderType, CallbackInfoReturnable<VertexConsumer> callback) {
        if (!EntityBatching.owns(this) || fixedBuffers.containsKey(renderType)) return;
        // Vanilla would draw the open shared type now (a new type replaces it): keep that order.
        if (lastSharedType != null && EntityBatching.batchable(renderType))
            ((MultiBufferSource.BufferSource) (Object) this).endBatch(lastSharedType);
        VertexConsumer batched = EntityBatching.buffer(renderType);
        if (batched != null) callback.setReturnValue(batched);
    }

    @Inject(method = {"endBatch()V", "endBatch(Lnet/minecraft/client/renderer/RenderType;)V", "endLastBatch()V"},
            at = @At("HEAD"))
    private void direct$drawBatchedFirst(CallbackInfo callback) {
        if (EntityBatching.owns(this)) EntityBatching.flush();
    }
}
