package com.redondoguibi.direct.optimization.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** SpriteContents.FrameInfo (package-private): frame index and duration in ticks. */
@Mixin(targets = "net.minecraft.client.renderer.texture.SpriteContents$FrameInfo")
public interface FrameInfoAccessor {
    @Accessor("index")
    int direct$index();

    @Accessor("time")
    int direct$time();
}
