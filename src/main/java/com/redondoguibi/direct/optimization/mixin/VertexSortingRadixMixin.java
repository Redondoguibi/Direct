package com.redondoguibi.direct.optimization.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import com.mojang.blaze3d.vertex.VertexSorting;
import com.redondoguibi.direct.optimization.RadixVertexSorting;

/**
 * Every distance sort of translucent quads (entity buffers, chunk sections) uses a radix sort with the exact order of
 * vanilla's comparator merge sort. The static fields {@code DISTANCE_TO_ORIGIN} and {@code ORTHOGRAPHIC_Z} are built
 * through the same method, so they are covered too. See {@link com.redondoguibi.direct.optimization.QuadSorting}.
 */
@Mixin(VertexSorting.class)
interface VertexSortingRadixMixin {
    @Inject(method = "byDistance(Lcom/mojang/blaze3d/vertex/VertexSorting$DistanceFunction;)Lcom/mojang/blaze3d/vertex/VertexSorting;",
            at = @At("HEAD"), cancellable = true)
    private static void direct$radixByDistance(VertexSorting.DistanceFunction function, CallbackInfoReturnable<VertexSorting> callback) {
        callback.setReturnValue(new RadixVertexSorting(function));
    }
}
