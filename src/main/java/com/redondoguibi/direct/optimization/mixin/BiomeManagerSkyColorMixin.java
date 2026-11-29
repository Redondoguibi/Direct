package com.redondoguibi.direct.optimization.mixin;

import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.redondoguibi.direct.optimization.ClientBiomes;

import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.Holder;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeManager;

/**
 * Sky and fog colour (ClientLevel.getSkyColor, FogRenderer.setupColor) each read 216 quart cells per frame through
 * this method. For the client level they are cached on the render thread until a client chunk changes.
 */
@Mixin(BiomeManager.class)
abstract class BiomeManagerSkyColorMixin {
    @Shadow @Final private BiomeManager.NoiseBiomeSource noiseBiomeSource;

    @WrapMethod(method = "getNoiseBiomeAtQuart")
    private Holder<Biome> direct$cachedQuart(int x, int y, int z, Operation<Holder<Biome>> original) {
        if (!(noiseBiomeSource instanceof ClientLevel)) return original.call(x, y, z);
        return ClientBiomes.quart(x, y, z, (cx, cy, cz) -> original.call(cx, cy, cz));
    }
}
