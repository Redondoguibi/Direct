package com.redondoguibi.direct.optimization.mixin;

import java.util.List;

import org.jetbrains.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import com.redondoguibi.direct.optimization.EntityCollisions;

import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.CommonLevelAccessor;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.shapes.VoxelShape;

/**
 * Entity movement ({@code Entity.collide}), {@code noCollision} and {@code getCollisions} all reach the entity part of
 * the collision test through this default method. With no collidable entity in range it returns vanilla's empty list
 * without walking the mobs; see {@link EntityCollisions}.
 */
@Mixin(CommonLevelAccessor.class)
interface CommonLevelAccessorCollisionMixin {
    @Inject(method = "getEntityCollisions(Lnet/minecraft/world/entity/Entity;Lnet/minecraft/world/phys/AABB;)Ljava/util/List;",
            at = @At("HEAD"), cancellable = true)
    private void direct$skipWithoutCollidable(@Nullable Entity entity, AABB box, CallbackInfoReturnable<List<VoxelShape>> callback) {
        if ((Object) this instanceof Level level && EntityCollisions.noneCollidable(level, entity, box)) callback.setReturnValue(List.of());
    }
}
