package com.redondoguibi.direct.optimization.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import com.redondoguibi.direct.optimization.ClientBiomes;

import net.minecraft.world.level.chunk.LevelChunk;

/** Every chunk entering, leaving or replacing another in the client storage can change visible biomes. */
@Mixin(targets = "net.minecraft.client.multiplayer.ClientChunkCache$Storage")
abstract class ClientChunkStorageBiomeEpochMixin {
    @Inject(method = "replace(ILnet/minecraft/world/level/chunk/LevelChunk;)V", at = @At("RETURN"))
    private void direct$replaced(int index, LevelChunk chunk, CallbackInfo callback) { ClientBiomes.invalidate(); }

    @Inject(method = "replace(ILnet/minecraft/world/level/chunk/LevelChunk;Lnet/minecraft/world/level/chunk/LevelChunk;)Lnet/minecraft/world/level/chunk/LevelChunk;",
            at = @At("RETURN"))
    private void direct$swapped(int index, LevelChunk chunk, LevelChunk replaceWith, CallbackInfoReturnable<LevelChunk> callback) {
        ClientBiomes.invalidate();
    }
}
