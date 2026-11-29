package com.redondoguibi.direct.optimization.mixin;

import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;

import net.minecraft.client.model.geom.ModelPart;

/**
 * Embeddium remove_streams: animated models reset every part each frame through
 * {@code root().getAllParts().forEach(ModelPart::resetPose)}, which vanilla builds as a recursive
 * concatenation of streams. The pre-order part list is computed once by the vanilla method and
 * streamed from then on. It is rebuilt when this part's direct child count changes, and the
 * feature is skipped when Entity Model Features (which swaps part trees at runtime) is installed.
 */
@Mixin(ModelPart.class)
abstract class ModelPartMixin {
    @Shadow @Final private Map<String, ModelPart> children;

    @Unique
    private List<ModelPart> direct$allParts;
    @Unique
    private int direct$allPartsChildCount;

    @WrapMethod(method = "getAllParts()Ljava/util/stream/Stream;")
    private Stream<ModelPart> direct$cachedAllParts(Operation<Stream<ModelPart>> original) {
        List<ModelPart> parts = this.direct$allParts;
        int childCount = this.children.size();
        if (parts == null || this.direct$allPartsChildCount != childCount) {
            parts = List.copyOf(original.call().toList());
            this.direct$allParts = parts;
            this.direct$allPartsChildCount = childCount;
        }
        return parts.stream();
    }
}
