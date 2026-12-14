package com.redondoguibi.direct.optimization.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

import com.mojang.blaze3d.vertex.BufferBuilder;

/** Vertices written so far: batched entity rendering records which entity wrote which vertices of each buffer. */
@Mixin(BufferBuilder.class)
public interface BufferBuilderVerticesAccessor {
    @Accessor("vertices")
    int direct$vertices();
}
