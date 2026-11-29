package com.redondoguibi.direct.optimization.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

import com.redondoguibi.direct.optimization.SectionVisibilityStamp;

import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;

/** Sodium entity culling: remembers the frame in which a section was last in the visible list. */
@Mixin(SectionRenderDispatcher.RenderSection.class)
abstract class RenderSectionVisibilityMixin implements SectionVisibilityStamp {
    @Unique
    private int direct$visibleFrame = Integer.MIN_VALUE;

    @Override
    public int direct$visibleFrame() {
        return this.direct$visibleFrame;
    }

    @Override
    public void direct$setVisibleFrame(int frame) {
        this.direct$visibleFrame = frame;
    }
}
