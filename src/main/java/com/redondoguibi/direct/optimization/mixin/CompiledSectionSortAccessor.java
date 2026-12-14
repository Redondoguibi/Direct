package com.redondoguibi.direct.optimization.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

import com.mojang.blaze3d.vertex.MeshData;

import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;

/** The translucent sort state vanilla keeps for re-sorts; {@code null} for a section with a fixed order. */
@Mixin(SectionRenderDispatcher.CompiledSection.class)
public interface CompiledSectionSortAccessor {
    @Accessor("transparencyState")
    MeshData.SortState direct$transparencyState();
}
