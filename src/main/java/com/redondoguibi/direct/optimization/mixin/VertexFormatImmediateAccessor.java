package com.redondoguibi.direct.optimization.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

import com.mojang.blaze3d.vertex.VertexBuffer;
import com.mojang.blaze3d.vertex.VertexFormat;

/** The format's immediate buffer, if created, without creating it. */
@Mixin(VertexFormat.class)
public interface VertexFormatImmediateAccessor {
    @Accessor("immediateDrawVertexBuffer")
    VertexBuffer direct$immediateBuffer();
}
