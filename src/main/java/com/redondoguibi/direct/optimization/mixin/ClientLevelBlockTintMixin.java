package com.redondoguibi.direct.optimization.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.redondoguibi.direct.optimization.ClientBiomes;

import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.world.level.biome.Biome;

/**
 * Biome colour blending reads (2r+1)^2 biomes per block, and neighbouring blocks share most of them. The biome at each
 * position is cached per meshing thread until a client chunk changes; the blend itself is still vanilla's.
 */
@Mixin(ClientLevel.class)
abstract class ClientLevelBlockTintMixin {
    @WrapOperation(method = "calculateBlockTint", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/multiplayer/ClientLevel;getBiome(Lnet/minecraft/core/BlockPos;)Lnet/minecraft/core/Holder;"))
    private Holder<Biome> direct$cachedBiome(ClientLevel level, BlockPos pos, Operation<Holder<Biome>> original) {
        return ClientBiomes.block(pos, at -> original.call(level, at));
    }
}
