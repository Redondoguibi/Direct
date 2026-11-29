package com.redondoguibi.direct.optimization.mixin;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;

import net.minecraft.client.model.HierarchicalModel;
import net.minecraft.client.model.geom.ModelPart;

/**
 * Embeddium remove_streams: keyframe animations (frogs, camels, wardens, sniffers, armadillos,
 * breezes, bats, many modded mobs) look up every animated bone by name each frame, and vanilla
 * answers with a stream over the whole part tree. The answer is remembered per model and name, and
 * recomputed by the vanilla method whenever {@code root()} returns a different part.
 */
@Mixin(HierarchicalModel.class)
abstract class HierarchicalModelMixin {
    @Shadow
    public abstract ModelPart root();

    @Unique
    private Map<String, Optional<ModelPart>> direct$descendants;
    @Unique
    private ModelPart direct$descendantsRoot;

    @WrapMethod(method = "getAnyDescendantWithName(Ljava/lang/String;)Ljava/util/Optional;")
    private Optional<ModelPart> direct$cachedDescendant(String name, Operation<Optional<ModelPart>> original) {
        ModelPart root = this.root();
        Map<String, Optional<ModelPart>> cache = this.direct$descendants;
        if (cache == null || this.direct$descendantsRoot != root) {
            cache = new HashMap<>();
            this.direct$descendants = cache;
            this.direct$descendantsRoot = root;
        }
        Optional<ModelPart> found = cache.get(name);
        if (found == null) {
            found = original.call(name);
            cache.put(name, found);
        }
        return found;
    }
}
