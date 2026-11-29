package com.redondoguibi.direct.mixin;

import java.util.function.Supplier;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import com.redondoguibi.direct.GpuStageProfiler;

import net.minecraft.util.profiling.InactiveProfiler;

/** Diagnostic, applied only with -Ddirect.gpuProfile=true: forwards profiler sections to GpuStageProfiler. */
@Mixin(InactiveProfiler.class)
abstract class ProfilerGpuProfileMixin {
    @Inject(method = "push(Ljava/lang/String;)V", at = @At("HEAD"))
    private void direct$push(String name, CallbackInfo callback) { GpuStageProfiler.push(name); }

    @Inject(method = "push(Ljava/util/function/Supplier;)V", at = @At("HEAD"))
    private void direct$pushSupplier(Supplier<String> name, CallbackInfo callback) { GpuStageProfiler.push(name.get()); }

    @Inject(method = "pop", at = @At("HEAD"))
    private void direct$pop(CallbackInfo callback) { GpuStageProfiler.pop(); }

    @Inject(method = "popPush(Ljava/lang/String;)V", at = @At("HEAD"))
    private void direct$popPush(String name, CallbackInfo callback) { GpuStageProfiler.popPush(name); }

    @Inject(method = "popPush(Ljava/util/function/Supplier;)V", at = @At("HEAD"))
    private void direct$popPushSupplier(Supplier<String> name, CallbackInfo callback) { GpuStageProfiler.popPush(name.get()); }
}
