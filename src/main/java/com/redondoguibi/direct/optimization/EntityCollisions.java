package com.redondoguibi.direct.optimization;

import java.lang.reflect.Method;

import org.jetbrains.annotations.Nullable;

import com.redondoguibi.direct.optimization.mixin.LevelEntityGetterAdapterAccessor;
import com.redondoguibi.direct.optimization.mixin.LevelEntityGetterInvoker;

import net.minecraft.util.AbortableIterationConsumer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.entity.EntitySection;
import net.minecraft.world.level.entity.EntitySectionStorage;
import net.minecraft.world.level.entity.LevelEntityGetterAdapter;
import net.minecraft.world.phys.AABB;

/**
 * Lithium's entity-collision shortcut (its {@code MINECART_BOAT_LIKE_COLLISION} class group), on the vanilla 1.21.1
 * entity sections: every moving entity asks {@code getEntityCollisions} for the entities its movement box touches,
 * and vanilla tests each one with {@code canBeCollidedWith()}, which {@link Entity} answers {@code false} and only a
 * few classes override (boats and shulkers in 1.21.1, some modded entities). Each entity section counts the entities
 * whose class overrides it; when no accessible section in the query's range holds one, the answer is the empty list
 * vanilla would have built after testing every mob in the area.
 *
 * <p>Exact: the sections visited are the ones vanilla's {@code getEntities} visits for the same box; a moving entity
 * whose class overrides {@code canCollideWith} (boats and minecarts also collide with pushable mobs) and any level
 * with part entities (the ender dragon, modded multipart mobs, which live outside the sections) take vanilla's path.
 */
public final class EntityCollisions {
    private EntityCollisions() {}

    /** Duck interface of {@link EntitySection}: entities in it whose class overrides {@code canBeCollidedWith}. */
    public interface Counted {
        int direct$collidable();
    }

    private static final ClassValue<Boolean> COLLIDABLE = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            return overrides(type, "canBeCollidedWith");
        }
    };

    private static final ClassValue<Boolean> CUSTOM_COLLIDE_WITH = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            return overrides(type, "canCollideWith", Entity.class);
        }
    };

    /** Whether {@code type} (an {@link Entity} subclass) declares its own version of the public method; unknown = yes. */
    static boolean overrides(Class<?> type, String name, Class<?>... parameters) {
        try {
            Method method = type.getMethod(name, parameters);
            return method.getDeclaringClass() != Entity.class;
        } catch (NoSuchMethodException | SecurityException exception) {
            return true;
        }
    }

    /** Whether an entity of this class may answer {@code true} to {@code canBeCollidedWith()}. */
    public static boolean collidable(Entity entity) {
        return COLLIDABLE.get(entity.getClass());
    }

    /**
     * True when vanilla's {@code getEntityCollisions(entity, box)} is certain to return an empty list without
     * looking at the entities: no accessible section that its entity query visits holds a collidable entity.
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    public static boolean noneCollidable(Level level, @Nullable Entity entity, AABB box) {
        if (entity != null && CUSTOM_COLLIDE_WITH.get(entity.getClass())) return false;
        if (!level.getPartEntities().isEmpty()) return false;
        if (!(((LevelEntityGetterInvoker) level).direct$entityGetter() instanceof LevelEntityGetterAdapter<?> adapter)) return false;
        EntitySectionStorage storage = ((LevelEntityGetterAdapterAccessor) adapter).direct$sectionStorage();
        Probe probe = new Probe();
        // The same box vanilla hands to getEntities (inflated by 1e-7), hence the same sections.
        storage.forEachAccessibleNonEmptySection(box.inflate(1.0E-7), probe);
        return !probe.found;
    }

    private static final class Probe implements AbortableIterationConsumer<EntitySection<?>> {
        boolean found;

        @Override
        public Continuation accept(EntitySection<?> section) {
            if (((Counted) section).direct$collidable() > 0) {
                found = true;
                return Continuation.ABORT;
            }
            return Continuation.CONTINUE;
        }
    }
}
