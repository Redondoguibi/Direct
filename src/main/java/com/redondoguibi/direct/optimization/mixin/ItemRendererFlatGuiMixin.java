package com.redondoguibi.direct.optimization.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.redondoguibi.direct.optimization.GuiItemQuads;

import net.minecraft.client.renderer.block.model.ItemTransform;
import net.minecraft.client.renderer.entity.ItemRenderer;
import net.minecraft.client.resources.model.BakedModel;
import net.minecraft.client.resources.model.SimpleBakedModel;
import net.minecraft.world.item.ItemDisplayContext;
import net.minecraft.world.item.ItemStack;

/**
 * ModernFix faster_item_rendering, exact variant (see {@link GuiItemQuads}): a plain generated item
 * in a GUI slot submits its front and back faces instead of every edge quad. The per-call
 * {@code RandomSource} of vanilla's renderModelLists is skipped with it (SimpleBakedModel ignores it).
 */
@Mixin(ItemRenderer.class)
abstract class ItemRendererFlatGuiMixin {
    @WrapOperation(method = "render(Lnet/minecraft/world/item/ItemStack;Lnet/minecraft/world/item/ItemDisplayContext;ZLcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;IILnet/minecraft/client/resources/model/BakedModel;)V",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/client/renderer/entity/ItemRenderer;renderModelLists(Lnet/minecraft/client/resources/model/BakedModel;Lnet/minecraft/world/item/ItemStack;IILcom/mojang/blaze3d/vertex/PoseStack;Lcom/mojang/blaze3d/vertex/VertexConsumer;)V"))
    private void direct$flatGuiItem(ItemRenderer renderer, BakedModel model, ItemStack stack, int light, int overlay,
            PoseStack poseStack, VertexConsumer buffer, Operation<Void> original,
            @Local(argsOnly = true) ItemDisplayContext displayContext) {
        if (displayContext == ItemDisplayContext.GUI && model.getClass() == SimpleBakedModel.class
                && model.getTransforms().gui == ItemTransform.NO_TRANSFORM && !GuiItemQuads.renderingLevel()
                && GuiItemQuads.viewedStraightOn(poseStack.last().pose())) {
            renderer.renderQuadList(poseStack, buffer, GuiItemQuads.visibleQuads(model), stack, light, overlay);
            return;
        }
        original.call(renderer, model, stack, light, overlay, poseStack, buffer);
    }
}
