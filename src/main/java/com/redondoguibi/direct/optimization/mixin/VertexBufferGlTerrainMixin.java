package com.redondoguibi.direct.optimization.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.blaze3d.vertex.VertexBuffer;
import com.redondoguibi.direct.optimization.GlTerrain;
import com.redondoguibi.direct.optimization.GlTerrainHolders;

/** Keeps Direct's GL terrain copy of a section layer in step with what vanilla uploads into the buffer. */
@Mixin(VertexBuffer.class)
abstract class VertexBufferGlTerrainMixin implements GlTerrainHolders.Buffer {
    @Unique private Object direct$glMesh;
    @Unique private int direct$glDrawnPass;

    @Override public Object direct$glMesh() { return direct$glMesh; }
    @Override public void direct$setGlMesh(Object mesh) { direct$glMesh = mesh; }
    @Override public int direct$glDrawnPass() { return direct$glDrawnPass; }
    @Override public void direct$setGlDrawnPass(int pass) { direct$glDrawnPass = pass; }
    @Unique private int direct$glRequested;
    @Override public int direct$glRequested() { return direct$glRequested; }
    @Override public void direct$setGlRequested(int generation) { direct$glRequested = generation; }

    @Inject(method = "upload(Lcom/mojang/blaze3d/vertex/MeshData;)V", at = @At("HEAD"))
    private void direct$mirrorGlTerrain(MeshData meshData, CallbackInfo callback) {
        if (direct$glMesh != null || GlTerrain.active()) GlTerrain.upload(this, meshData);
    }

    @Inject(method = "close", at = @At("HEAD"))
    private void direct$releaseGlTerrain(CallbackInfo callback) {
        if (direct$glMesh != null) GlTerrain.releaseMesh(this);
    }
}
