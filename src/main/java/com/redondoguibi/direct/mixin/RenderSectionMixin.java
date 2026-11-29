package com.redondoguibi.direct.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import com.redondoguibi.direct.Dx12GlInterop;
import com.redondoguibi.direct.TerrainMeshStore;

import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;

@Mixin(SectionRenderDispatcher.RenderSection.class)
abstract class RenderSectionMixin implements Dx12GlInterop.OwnedSection {
    @Shadow
    public abstract BlockPos getOrigin();

    // Which base layers DX12 drew for this section, valid while the stamp matches the interop's current one.
    @Unique private int direct$ownedStamp;
    @Unique private int direct$ownedLayers;

    @Override public int direct$ownedStamp() { return direct$ownedStamp; }
    @Override public int direct$ownedLayers() { return direct$ownedLayers; }
    @Override public void direct$own(int stamp, int layers) { direct$ownedStamp = stamp; direct$ownedLayers = layers; }

    @Inject(method="setCompiled",at=@At("RETURN"))
    private void direct$committed(SectionRenderDispatcher.CompiledSection compiled,CallbackInfo ci){
        TerrainMeshStore.vanillaCommitted((SectionRenderDispatcher.RenderSection)(Object)this);
    }

    @Inject(method = "reset", at = @At("HEAD"))
    private void direct$removeTerrain(CallbackInfo callback) {
        direct$ownedStamp = 0;
        if(TerrainMeshStore.isCaptureEnabled())TerrainMeshStore.remove(SectionPos.of(getOrigin()));
    }
}
