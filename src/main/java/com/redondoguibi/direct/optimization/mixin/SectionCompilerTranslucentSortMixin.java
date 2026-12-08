package com.redondoguibi.direct.optimization.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.blaze3d.vertex.VertexSorting;
import com.redondoguibi.direct.optimization.TranslucentSort;

import net.minecraft.client.renderer.chunk.SectionCompiler;

/**
 * The translucent layer's first sort, on the meshing thread: a section whose order holds from every camera position
 * gets it here and keeps no sort state, so vanilla never re-sorts it. See {@link TranslucentSort}.
 */
@Mixin(SectionCompiler.class)
abstract class SectionCompilerTranslucentSortMixin {
    @WrapOperation(method = "compile(Lnet/minecraft/core/SectionPos;Lnet/minecraft/client/renderer/chunk/RenderChunkRegion;"
            + "Lcom/mojang/blaze3d/vertex/VertexSorting;Lnet/minecraft/client/renderer/SectionBufferBuilderPack;"
            + "Ljava/util/List;)Lnet/minecraft/client/renderer/chunk/SectionCompiler$Results;", at = @At(value = "INVOKE",
            target = "Lcom/mojang/blaze3d/vertex/MeshData;sortQuads(Lcom/mojang/blaze3d/vertex/ByteBufferBuilder;"
                    + "Lcom/mojang/blaze3d/vertex/VertexSorting;)Lcom/mojang/blaze3d/vertex/MeshData$SortState;"))
    private MeshData.SortState direct$staticTranslucentOrder(MeshData mesh, ByteBufferBuilder buffer, VertexSorting sorting,
            Operation<MeshData.SortState> original) {
        return TranslucentSort.sort(mesh, buffer, sorting, (m, b, s) -> original.call(m, b, s));
    }
}
