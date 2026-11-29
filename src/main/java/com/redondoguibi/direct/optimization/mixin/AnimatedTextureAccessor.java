package com.redondoguibi.direct.optimization.mixin;

import java.util.List;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;

/** SpriteContents.AnimatedTexture is package-private: its frame list and upload, by name only. */
@Mixin(targets = "net.minecraft.client.renderer.texture.SpriteContents$AnimatedTexture")
public interface AnimatedTextureAccessor {
    @Accessor("frames")
    List<?> direct$frames();

    @Invoker("uploadFrame")
    void direct$uploadFrame(int x, int y, int frameIndex);
}
