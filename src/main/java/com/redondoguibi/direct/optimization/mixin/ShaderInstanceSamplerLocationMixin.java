package com.redondoguibi.direct.optimization.mixin;

import java.util.List;

import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;

import net.minecraft.client.renderer.ShaderInstance;

/**
 * Vanilla asks the driver for the location of every sampler each time a shader is applied, although
 * {@code updateLocations} stored them, in the same order as {@code samplerNames}, when the program was linked (a
 * linked program's locations never change). The stored location is returned instead of the
 * {@code glGetUniformLocation} call: one driver round trip less per sampler per draw setup.
 */
@Mixin(ShaderInstance.class)
abstract class ShaderInstanceSamplerLocationMixin {
    @Shadow @Final private List<String> samplerNames;
    @Shadow @Final private List<Integer> samplerLocations;

    @WrapOperation(method = "apply()V", at = @At(value = "INVOKE",
            target = "Lcom/mojang/blaze3d/shaders/Uniform;glGetUniformLocation(ILjava/lang/CharSequence;)I"))
    private int direct$storedSamplerLocation(int program, CharSequence name, Operation<Integer> original) {
        int index = samplerNames.indexOf(name);
        if (index < 0 || index >= samplerLocations.size()) return original.call(program, name);
        return samplerLocations.get(index);
    }
}
