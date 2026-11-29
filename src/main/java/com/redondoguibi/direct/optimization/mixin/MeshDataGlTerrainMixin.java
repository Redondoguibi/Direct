package com.redondoguibi.direct.optimization.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import com.mojang.blaze3d.vertex.MeshData;
import com.redondoguibi.direct.optimization.GlTerrainHolders;
import com.redondoguibi.direct.optimization.GlTerrainPacker;

/** Carries the GL terrain's compact copy from the meshing thread to the upload; freed with the mesh. */
@Mixin(MeshData.class)
abstract class MeshDataGlTerrainMixin implements GlTerrainHolders.Packed {
    @Unique private volatile GlTerrainPacker.Packed direct$glPacked;

    @Override public GlTerrainPacker.Packed direct$glPacked() { return direct$glPacked; }

    @Override public void direct$setGlPacked(GlTerrainPacker.Packed packed) {
        GlTerrainPacker.Packed previous = direct$glPacked;
        direct$glPacked = packed;
        if (previous != null && previous != packed) previous.free();
    }

    @Inject(method = "close", at = @At("HEAD"))
    private void direct$freeGlPacked(CallbackInfo callback) {
        GlTerrainPacker.Packed packed = direct$glPacked;
        direct$glPacked = null;
        if (packed != null) packed.free();
    }
}
