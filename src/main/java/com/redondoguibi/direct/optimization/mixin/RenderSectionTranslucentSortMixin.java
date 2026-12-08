package com.redondoguibi.direct.optimization.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import com.redondoguibi.direct.optimization.TranslucentSort;

import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;

/**
 * A section with a fixed translucent order is not re-sorted, and does not take one of the 15 re-sorts vanilla allows
 * per block of camera movement. Every other section goes through vanilla unchanged.
 */
@Mixin(SectionRenderDispatcher.RenderSection.class)
abstract class RenderSectionTranslucentSortMixin {
    @Shadow public abstract SectionRenderDispatcher.CompiledSection getCompiled();

    @Inject(method = "resortTransparency", at = @At("HEAD"), cancellable = true)
    private void direct$skipFixedOrder(RenderType renderType, SectionRenderDispatcher dispatcher,
            CallbackInfoReturnable<Boolean> callback) {
        SectionRenderDispatcher.CompiledSection compiled = getCompiled();
        if (TranslucentSort.skipResort(((CompiledSectionSortAccessor) compiled).direct$transparencyState(),
                !compiled.isEmpty(renderType))) callback.setReturnValue(false);
    }
}
