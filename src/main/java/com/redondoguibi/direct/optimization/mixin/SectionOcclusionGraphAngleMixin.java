package com.redondoguibi.direct.optimization.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.redondoguibi.direct.optimization.GraphAngleCulling;

import net.minecraft.client.renderer.SectionOcclusionGraph;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.phys.Vec3;

/**
 * Exact angle occlusion (see {@link GraphAngleCulling}) inside vanilla's breadth-first section
 * search. Vanilla only asks whether the faces connect through the section's geometry; a
 * straight-through connection no sight line from the camera can follow is now refused as well. The
 * search runs on the background full-update thread and on the render thread; the test is pure.
 * Applies only with smart culling, the only mode in which vanilla consults face connectivity.
 */
@Mixin(SectionOcclusionGraph.class)
abstract class SectionOcclusionGraphAngleMixin {
    @WrapOperation(method = "runUpdates", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/chunk/SectionRenderDispatcher$CompiledSection;facesCanSeeEachother(Lnet/minecraft/core/Direction;Lnet/minecraft/core/Direction;)Z"))
    private boolean direct$refuseImpossibleStraightPaths(SectionRenderDispatcher.CompiledSection compiled,
            Direction entry, Direction exit, Operation<Boolean> original,
            @Local(argsOnly = true) Vec3 cameraPosition, @Local(ordinal = 0) SectionRenderDispatcher.RenderSection section) {
        if (entry == exit.getOpposite()) {
            BlockPos origin = section.getOrigin();
            if (GraphAngleCulling.straightThroughImpossible(exit, cameraPosition.x - (origin.getX() + 8.0),
                    cameraPosition.y - (origin.getY() + 8.0), cameraPosition.z - (origin.getZ() + 8.0))) return false;
        }
        return original.call(compiled, entry, exit);
    }
}
