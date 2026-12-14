package com.redondoguibi.direct.optimization.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import com.redondoguibi.direct.optimization.BatchedDrawState;

import net.minecraft.client.renderer.texture.AbstractTexture;

/**
 * Batched windows ({@link BatchedDrawState}): a texture whose filters were already set to the same values in this
 * window is only bound, as vanilla binds it; the two {@code glTexParameteri} calls are not repeated.
 */
@Mixin(AbstractTexture.class)
abstract class AbstractTextureBatchedStateMixin {
    @Unique private int direct$filterWindow;
    @Unique private boolean direct$filterBlur, direct$filterMipmap;

    @Shadow
    public abstract void bind();

    @Inject(method = "setFilter(ZZ)V", at = @At("HEAD"), cancellable = true)
    private void direct$sameFilter(boolean blur, boolean mipmap, CallbackInfo ci) {
        int window = BatchedDrawState.window();
        if (window == 0) return;
        if (direct$filterWindow == window && direct$filterBlur == blur && direct$filterMipmap == mipmap) {
            bind();
            BatchedDrawState.filterSkipped();
            ci.cancel();
            return;
        }
        direct$filterWindow = window;
        direct$filterBlur = blur;
        direct$filterMipmap = mipmap;
    }
}
