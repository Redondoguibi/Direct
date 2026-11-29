package com.redondoguibi.direct.optimization.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import com.redondoguibi.direct.optimization.ClientBiomes;

import net.minecraft.client.multiplayer.ClientLevel;

/** A new client level (world join, dimension change): nothing cached for the previous one may be served. */
@Mixin(ClientLevel.class)
abstract class ClientLevelBiomeEpochMixin {
    @Inject(method = "<init>", at = @At("RETURN"))
    private void direct$newLevel(CallbackInfo callback) { ClientBiomes.invalidate(); }
}
