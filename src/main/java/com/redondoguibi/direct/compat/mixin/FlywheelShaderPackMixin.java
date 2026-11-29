package com.redondoguibi.direct.compat.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * DX12-only mode with Flywheel (Create): Flywheel draws its instances with its own OpenGL pipeline, which the DX12
 * backend never sees. Flywheel already handles the same situation for Iris: its instancing and indirect backends are
 * supported only while {@code ShadersModHelper.isShaderPackInUse()} is false, so with a shader pack it falls back to
 * its "off" backend and Create draws through its ordinary block-entity renderers. Reporting a pack in use here makes
 * Flywheel take that same path, which goes through Minecraft's renderer and is mirrored by Direct. In Flywheel 1.0.6
 * only those two backend checks call this method. Applied only in DX12-only mode (DirectFlywheelMixinPlugin).
 */
@Pseudo
@Mixin(targets = "dev.engine_room.flywheel.lib.util.ShadersModHelper", remap = false)
abstract class FlywheelShaderPackMixin {
    @Inject(method = "isShaderPackInUse()Z", at = @At("HEAD"), cancellable = true, remap = false)
    private static void direct$dx12Backend(CallbackInfoReturnable<Boolean> callback) {
        callback.setReturnValue(true);
    }
}
