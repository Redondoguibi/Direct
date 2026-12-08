package com.redondoguibi.direct.optimization.mixin;

import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.vertex.PoseStack;
import com.redondoguibi.direct.optimization.EntityBatching;

import net.minecraft.client.Camera;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.LightTexture;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderBuffers;
import net.minecraft.client.renderer.blockentity.BlockEntityRenderDispatcher;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.block.entity.BlockEntity;

/**
 * Opens the batching window of {@link EntityBatching} for the entities and again for the block entities of
 * renderLevel, closes it before the destroy-progress overlay, and marks each entity and block entity as one model
 * so overlays keep their order after the base they cover.
 */
@Mixin(LevelRenderer.class)
abstract class LevelRendererBatchingMixin {
    @Shadow @Final private RenderBuffers renderBuffers;

    @Inject(method = "renderLevel", at = @At("HEAD"))
    private void direct$batchingReset(DeltaTracker deltaTracker, boolean renderBlockOutline, Camera camera,
            GameRenderer gameRenderer, LightTexture lightTexture, Matrix4f frustumMatrix, Matrix4f projectionMatrix,
            CallbackInfo callback) {
        // A window left open by an exception in the last frame is drawn and closed.
        EntityBatching.endWindow();
    }

    @Inject(method = "renderLevel", at = @At(value = "INVOKE_STRING",
            target = "Lnet/minecraft/util/profiling/ProfilerFiller;popPush(Ljava/lang/String;)V", args = "ldc=entities",
            shift = At.Shift.AFTER))
    private void direct$batchEntities(DeltaTracker deltaTracker, boolean renderBlockOutline, Camera camera,
            GameRenderer gameRenderer, LightTexture lightTexture, Matrix4f frustumMatrix, Matrix4f projectionMatrix,
            CallbackInfo callback) {
        EntityBatching.beginWindow(renderBuffers.bufferSource());
    }

    @Inject(method = "renderLevel", at = @At(value = "INVOKE_STRING",
            target = "Lnet/minecraft/util/profiling/ProfilerFiller;popPush(Ljava/lang/String;)V", args = "ldc=blockentities",
            shift = At.Shift.AFTER))
    private void direct$batchBlockEntities(DeltaTracker deltaTracker, boolean renderBlockOutline, Camera camera,
            GameRenderer gameRenderer, LightTexture lightTexture, Matrix4f frustumMatrix, Matrix4f projectionMatrix,
            CallbackInfo callback) {
        // Content added between the passes (AFTER_ENTITIES stage) is drawn before the block entities, as in vanilla.
        EntityBatching.beginWindow(renderBuffers.bufferSource());
    }

    @Inject(method = "renderLevel", at = @At(value = "INVOKE_STRING",
            target = "Lnet/minecraft/util/profiling/ProfilerFiller;popPush(Ljava/lang/String;)V", args = "ldc=destroyProgress"))
    private void direct$batchingEnd(DeltaTracker deltaTracker, boolean renderBlockOutline, Camera camera,
            GameRenderer gameRenderer, LightTexture lightTexture, Matrix4f frustumMatrix, Matrix4f projectionMatrix,
            CallbackInfo callback) {
        EntityBatching.endWindow();
    }

    @WrapMethod(method = "renderEntity")
    private void direct$entityGroup(Entity entity, double cameraX, double cameraY, double cameraZ, float partialTick,
            PoseStack poseStack, MultiBufferSource bufferSource, Operation<Void> original) {
        EntityBatching.startGroup();
        try {
            original.call(entity, cameraX, cameraY, cameraZ, partialTick, poseStack, bufferSource);
        } finally {
            EntityBatching.endGroup();
        }
    }

    @WrapOperation(method = "renderLevel", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/blockentity/BlockEntityRenderDispatcher;render(Lnet/minecraft/world/level/block/entity/BlockEntity;FLcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;)V"))
    private void direct$blockEntityGroup(BlockEntityRenderDispatcher dispatcher, BlockEntity blockEntity, float partialTick,
            PoseStack poseStack, MultiBufferSource bufferSource, Operation<Void> original) {
        EntityBatching.startGroup();
        try {
            original.call(dispatcher, blockEntity, partialTick, poseStack, bufferSource);
        } finally {
            EntityBatching.endGroup();
        }
    }
}
