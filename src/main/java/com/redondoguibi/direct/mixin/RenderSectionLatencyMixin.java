package com.redondoguibi.direct.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import com.redondoguibi.direct.SectionLatency;

import net.minecraft.client.renderer.chunk.RenderRegionCache;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;

/**
 * {@code -Ddirect.sectionLatency=true} only (see {@link SectionLatency}). Changes made while a compile is in flight
 * belong to the next compile; a compile that replaces a cancelled one keeps the oldest pending change.
 */
@Mixin(SectionRenderDispatcher.RenderSection.class)
abstract class RenderSectionLatencyMixin {
    @Unique private long direct$changedAt, direct$inFlightChangedAt, direct$scheduledAt;
    @Unique private boolean direct$edit, direct$inFlightEdit;

    @Inject(method = "setDirty", at = @At("HEAD"))
    private void direct$changed(boolean playerChanged, CallbackInfo callback) {
        if (direct$changedAt == 0) direct$changedAt = System.nanoTime();
        direct$edit |= playerChanged;
    }

    @Inject(method = "reset", at = @At("HEAD"))
    private void direct$recycled(CallbackInfo callback) {
        direct$changedAt = System.nanoTime();
        direct$edit = false;
        direct$inFlightChangedAt = 0;
        direct$inFlightEdit = false;
        direct$scheduledAt = 0;
    }

    @Inject(method = "createCompileTask", at = @At("HEAD"))
    private void direct$scheduled(RenderRegionCache cache, CallbackInfoReturnable<?> callback) {
        if (direct$changedAt == 0) return;
        if (direct$inFlightChangedAt == 0) {
            direct$inFlightChangedAt = direct$changedAt;
            direct$scheduledAt = System.nanoTime();
        }
        direct$inFlightEdit |= direct$edit;
        direct$changedAt = 0;
        direct$edit = false;
    }

    @Inject(method = "setCompiled", at = @At("RETURN"))
    private void direct$inPlace(SectionRenderDispatcher.CompiledSection compiled, CallbackInfo callback) {
        if (direct$inFlightChangedAt == 0) return;
        long now = System.nanoTime();
        SectionLatency.record(direct$inFlightEdit, now - direct$inFlightChangedAt, now - direct$scheduledAt);
        direct$inFlightChangedAt = 0;
        direct$inFlightEdit = false;
        direct$scheduledAt = 0;
    }
}
