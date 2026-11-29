package com.redondoguibi.direct.optimization.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import com.redondoguibi.direct.optimization.ClientBiomes;

import net.minecraft.world.level.chunk.LevelChunk;

/** A loaded client chunk refilled from a packet (biomes included), or given new biomes by a packet. */
@Mixin(LevelChunk.class)
abstract class LevelChunkBiomeEpochMixin {
    @Inject(method = "replaceWithPacketData", at = @At("RETURN"))
    private void direct$refilled(CallbackInfo callback) { ClientBiomes.invalidate(); }

    @Inject(method = "replaceBiomes", at = @At("RETURN"))
    private void direct$biomesReplaced(CallbackInfo callback) { ClientBiomes.invalidate(); }
}
