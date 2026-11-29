package com.redondoguibi.direct.optimization.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

import com.mojang.blaze3d.vertex.VertexBuffer;
import com.redondoguibi.direct.optimization.GlTerrainHolders;

import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;

/** The section's opaque-layer buffers without a map lookup per layer per frame (the buffer map is final). */
@Mixin(SectionRenderDispatcher.RenderSection.class)
abstract class RenderSectionGlTerrainMixin implements GlTerrainHolders.Section {
    @Unique private VertexBuffer[] direct$glBuffers;

    @Override public VertexBuffer[] direct$glBuffers() {
        VertexBuffer[] buffers = direct$glBuffers;
        if (buffers == null) {
            var self = (SectionRenderDispatcher.RenderSection) (Object) this;
            buffers = new VertexBuffer[] {self.getBuffer(RenderType.solid()), self.getBuffer(RenderType.cutoutMipped()),
                    self.getBuffer(RenderType.cutout())};
            direct$glBuffers = buffers;
        }
        return buffers;
    }
}
