package com.redondoguibi.direct.optimization.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.redondoguibi.direct.optimization.ClientBiomes;

import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.QuartPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;

/**
 * doAnimateTick looks up the biome of about 1300 random positions per tick only to ask for its ambient particle. When
 * no section around the position can hold a biome with one, the lookup is skipped and a biome without one is
 * answered. The caller only reads that particle, and the lookup consumes no randomness, so nothing else changes.
 */
@Mixin(ClientLevel.class)
abstract class ClientLevelAmbientParticleMixin implements ClientBiomes.Level {
    @Unique private Holder<Biome> direct$uncached;

    @Override public LevelChunk direct$loadedChunk(int chunkX, int chunkZ) {
        return ((ClientLevel) (Object) this).getChunkSource().getChunk(chunkX, chunkZ, ChunkStatus.BIOMES, false)
                instanceof LevelChunk chunk ? chunk : null;
    }

    /** What getNoiseBiome answers for chunks the client does not have (plains in vanilla). */
    @Override public Holder<Biome> direct$uncachedBiome() {
        Holder<Biome> uncached = direct$uncached;
        if (uncached == null) direct$uncached = uncached = ((ClientLevel) (Object) this).getUncachedNoiseBiome(0, 0, 0);
        return uncached;
    }

    @Override public int direct$minQuartY() { return QuartPos.fromBlock(((ClientLevel) (Object) this).getMinBuildHeight()); }

    @Override public int direct$maxQuartY() {
        var level = (ClientLevel) (Object) this;
        return QuartPos.fromBlock(level.getMinBuildHeight()) + QuartPos.fromBlock(level.getHeight()) - 1;
    }

    @WrapOperation(method = "doAnimateTick", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/multiplayer/ClientLevel;getBiome(Lnet/minecraft/core/BlockPos;)Lnet/minecraft/core/Holder;"))
    private Holder<Biome> direct$skipQuietBiome(ClientLevel level, BlockPos pos, Operation<Holder<Biome>> original) {
        Holder<Biome> quiet = direct$uncachedBiome();
        if (!ClientBiomes.HAS_AMBIENT.test(quiet) && ClientBiomes.noAmbientParticle(this, pos)) return quiet;
        return original.call(level, pos);
    }
}
