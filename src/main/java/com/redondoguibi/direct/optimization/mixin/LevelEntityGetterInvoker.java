package com.redondoguibi.direct.optimization.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.entity.LevelEntityGetter;

/** Level's entity getter (protected), for {@link com.redondoguibi.direct.optimization.EntityCollisions}. */
@Mixin(Level.class)
public interface LevelEntityGetterInvoker {
    @Invoker("getEntities")
    LevelEntityGetter<Entity> direct$entityGetter();
}
