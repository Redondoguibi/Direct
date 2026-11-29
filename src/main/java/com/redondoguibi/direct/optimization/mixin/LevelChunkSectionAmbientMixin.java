package com.redondoguibi.direct.optimization.mixin;

import java.util.function.Predicate;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

import com.redondoguibi.direct.optimization.ClientBiomes;

import net.minecraft.core.Holder;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainerRO;

/** The palette is checked again only when the section gets a new biome container (the client replaces, never edits, them). */
@Mixin(LevelChunkSection.class)
abstract class LevelChunkSectionAmbientMixin implements ClientBiomes.SectionAmbient {
    @Shadow private PalettedContainerRO<Holder<Biome>> biomes;
    @Unique private Object direct$checkedBiomes;
    @Unique private boolean direct$ambient;

    @Override public boolean direct$mayHaveAmbientBiome(Predicate<Holder<Biome>> ambient) {
        PalettedContainerRO<Holder<Biome>> current = biomes;
        if (current != direct$checkedBiomes) {
            direct$ambient = current.maybeHas(ambient);
            direct$checkedBiomes = current;
        }
        return direct$ambient;
    }
}
