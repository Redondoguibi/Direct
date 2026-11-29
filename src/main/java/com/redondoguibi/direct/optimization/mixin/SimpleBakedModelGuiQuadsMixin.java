package com.redondoguibi.direct.optimization.mixin;

import java.util.List;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

import com.redondoguibi.direct.optimization.GuiItemQuads;

import net.minecraft.client.renderer.block.model.BakedQuad;
import net.minecraft.client.resources.model.SimpleBakedModel;

/** Per-model cache of the quads a head-on GUI view can see. Models are rebuilt on resource reload. */
@Mixin(SimpleBakedModel.class)
abstract class SimpleBakedModelGuiQuadsMixin implements GuiItemQuads.Cache {
    @Unique
    private volatile List<BakedQuad> direct$guiQuads;

    @Override
    public List<BakedQuad> direct$guiQuads() {
        return this.direct$guiQuads;
    }

    @Override
    public void direct$setGuiQuads(List<BakedQuad> quads) {
        this.direct$guiQuads = quads;
    }
}
