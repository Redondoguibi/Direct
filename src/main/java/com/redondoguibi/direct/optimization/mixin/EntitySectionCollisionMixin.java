package com.redondoguibi.direct.optimization.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import com.redondoguibi.direct.optimization.EntityCollisions;

import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.entity.EntityAccess;
import net.minecraft.world.level.entity.EntitySection;

/**
 * Counts the entities of each section whose class overrides {@code canBeCollidedWith()} (boats and shulkers in
 * 1.21.1, some modded entities). Every entity enters and leaves a section through these two methods.
 */
@Mixin(EntitySection.class)
abstract class EntitySectionCollisionMixin implements EntityCollisions.Counted {
    @Unique
    private int direct$collidable;

    @Override
    public int direct$collidable() {
        return direct$collidable;
    }

    @Inject(method = "add(Lnet/minecraft/world/level/entity/EntityAccess;)V", at = @At("TAIL"))
    private void direct$countAdded(EntityAccess entity, CallbackInfo callback) {
        if (entity instanceof Entity added && EntityCollisions.collidable(added)) direct$collidable++;
    }

    @Inject(method = "remove(Lnet/minecraft/world/level/entity/EntityAccess;)Z", at = @At("RETURN"))
    private void direct$countRemoved(EntityAccess entity, CallbackInfoReturnable<Boolean> callback) {
        if (callback.getReturnValueZ() && entity instanceof Entity removed && EntityCollisions.collidable(removed)) direct$collidable--;
    }
}
