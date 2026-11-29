package com.redondoguibi.direct.optimization.mixin;

import java.util.Set;

import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

import com.redondoguibi.direct.optimization.GlTerrainHolders;

import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;

/** Caches which opaque layers a compiled section has; its layer set is complete before the section is published. */
@Mixin(SectionRenderDispatcher.CompiledSection.class)
abstract class CompiledSectionGlTerrainMixin implements GlTerrainHolders.Compiled {
    @Shadow @Final Set<RenderType> hasBlocks;
    @Unique private int direct$glLayerMask = -1;

    @Override public int direct$glLayerMask() {
        int mask = direct$glLayerMask;
        if (mask < 0) {
            mask = (hasBlocks.contains(RenderType.solid()) ? 1 : 0) | (hasBlocks.contains(RenderType.cutoutMipped()) ? 2 : 0)
                    | (hasBlocks.contains(RenderType.cutout()) ? 4 : 0) | (hasBlocks.contains(RenderType.translucent()) ? 8 : 0);
            direct$glLayerMask = mask;
        }
        return mask;
    }
}
