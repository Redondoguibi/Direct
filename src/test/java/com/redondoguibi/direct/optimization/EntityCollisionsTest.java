package com.redondoguibi.direct.optimization;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.animal.Cow;
import net.minecraft.world.entity.animal.Sheep;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.monster.Shulker;
import net.minecraft.world.entity.monster.Zombie;
import net.minecraft.world.entity.npc.Villager;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.vehicle.AbstractMinecart;
import net.minecraft.world.entity.vehicle.Boat;
import net.minecraft.world.entity.vehicle.Minecart;

/**
 * Which classes the section counters treat as collidable. Only class literals are used: getMethod does not initialize
 * the entity classes, which would need the game's bootstrap.
 */
class EntityCollisionsTest {
    @Test
    void collidableClassesAreTheOnesOverridingCanBeCollidedWith() {
        // In 1.21.1 only boats and shulkers are hard to the touch; minecarts collide through their own canCollideWith.
        for (Class<?> hard : new Class<?>[]{Boat.class, Shulker.class})
            assertTrue(EntityCollisions.overrides(hard, "canBeCollidedWith"), hard.getSimpleName());
        for (Class<?> soft : new Class<?>[]{AbstractMinecart.class, Minecart.class, Cow.class, Sheep.class, Zombie.class,
                Villager.class, ItemEntity.class, Player.class})
            assertFalse(EntityCollisions.overrides(soft, "canBeCollidedWith"), soft.getSimpleName());
    }

    @Test
    void vehiclesThatCollideWithMobsTakeVanillasPath() {
        // Boats and minecarts also collide with pushable mobs (Boat.canVehicleCollide): their own queries are not skipped.
        assertTrue(EntityCollisions.overrides(Boat.class, "canCollideWith", Entity.class));
        assertTrue(EntityCollisions.overrides(Minecart.class, "canCollideWith", Entity.class));
        assertTrue(EntityCollisions.overrides(AbstractMinecart.class, "canCollideWith", Entity.class));
        for (Class<?> mob : new Class<?>[]{Cow.class, Zombie.class, Villager.class, ItemEntity.class, Player.class})
            assertFalse(EntityCollisions.overrides(mob, "canCollideWith", Entity.class), mob.getSimpleName());
    }

    @Test
    void unknownMethodCountsAsOverridden() {
        assertTrue(EntityCollisions.overrides(Cow.class, "noSuchMethodHere"));
    }
}
