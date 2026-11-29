package com.redondoguibi.direct.optimization.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import com.llamalad7.mixinextras.sugar.Local;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;

/**
 * Sodium BlockOcclusionCache shortcut for the most common case of chunk meshing: the neighbour is a
 * solid full cube. Its face toward this block is then the whole face, so vanilla's
 * {@code joinIsNotEmpty(own, full, ONLY_FIRST)} is false for any non-empty own face shape and the
 * face is hidden; an empty own shape is drawn, exactly as vanilla's early {@code isEmpty} return.
 *
 * <p>The shortcut runs where vanilla is about to allocate its {@code BlockStatePairKey}, after the
 * {@code skipRendering} and NeoForge {@code hidesNeighborFace} checks and inside the
 * {@code canOcclude} branch, so every earlier rule is unchanged. It avoids the key allocation, the
 * thread-local lookup, hashing and LRU maintenance. {@code isSolidRender} reads the state cache (a
 * field) for every cached state and is computed with the same shapes vanilla would use otherwise.
 */
@Mixin(Block.class)
abstract class BlockFaceCullingMixin {
    @Inject(method = "shouldRenderFace", at = @At(value = "NEW",
            target = "net/minecraft/world/level/block/Block$BlockStatePairKey"), cancellable = true)
    private static void direct$solidNeighbour(BlockState state, BlockGetter level, BlockPos offset, Direction face,
            BlockPos pos, CallbackInfoReturnable<Boolean> callback, @Local(ordinal = 1) BlockState neighbour) {
        if (!neighbour.isSolidRender(level, pos)) return;
        callback.setReturnValue(!state.isSolidRender(level, offset)
                && state.getFaceOcclusionShape(level, offset, face).isEmpty());
    }
}
