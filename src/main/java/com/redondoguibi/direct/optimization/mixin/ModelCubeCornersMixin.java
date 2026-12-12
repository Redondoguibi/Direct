package com.redondoguibi.direct.optimization.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.redondoguibi.direct.optimization.ModelCubes;

import net.minecraft.client.model.geom.ModelPart;

/**
 * Entity model cubes transform each of their 8 corners once instead of each of their 24 vertices; the vertex stream is
 * identical. The shape is read on the first call; a cube whose fields cannot be read keeps vanilla's method.
 */
@Mixin(ModelPart.Cube.class)
abstract class ModelCubeCornersMixin {
    @Unique
    private ModelCubes.Shape direct$shape;
    @Unique
    private boolean direct$shapeRead;

    @Inject(method = "compile(Lcom/mojang/blaze3d/vertex/PoseStack$Pose;Lcom/mojang/blaze3d/vertex/VertexConsumer;III)V",
            at = @At("HEAD"), cancellable = true)
    private void direct$compileByCorner(PoseStack.Pose pose, VertexConsumer buffer, int packedLight, int packedOverlay, int color,
            CallbackInfo callback) {
        ModelCubes.Shape shape = direct$shape;
        if (shape == null) {
            if (direct$shapeRead) return;
            direct$shape = shape = ModelCubes.of((ModelPart.Cube) (Object) this);
            direct$shapeRead = true;
            if (shape == null) return;
        }
        shape.compile(pose, buffer, packedLight, packedOverlay, color);
        callback.cancel();
    }
}
