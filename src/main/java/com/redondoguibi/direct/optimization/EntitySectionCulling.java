package com.redondoguibi.direct.optimization;

import java.lang.reflect.Method;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.entity.EntityRenderer;
import net.minecraft.client.renderer.entity.LivingEntityRenderer;
import net.minecraft.client.renderer.entity.MobRenderer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Leashable;
import net.minecraft.world.entity.projectile.FishingHook;
import net.minecraft.world.phys.AABB;

/**
 * Sodium's entity culling (SodiumWorldRenderer.isEntityVisible), on top of vanilla's own section
 * graph: an entity that already passed the frustum test is skipped when none of the render sections
 * its culling box touches is in this frame's {@code visibleSections}. Vanilla already hides block
 * entities of invisible sections; entities were only frustum-tested.
 *
 * <p>Kept visible: glowing, named, outlined, leashed, fishing hooks (their line ends elsewhere),
 * {@code noCulling}, very large or non-finite boxes, boxes outside the build height, sections the
 * view area cannot resolve, and every renderer class that overrides {@code shouldRender} (beams of
 * guardians and end crystals, modded effects) because its visibility is not described by the box.
 */
public final class EntitySectionCulling {
    /** Sodium's limit: bigger boxes would visit many sections and are rarely fully hidden. */
    static final double MAX_CHECKED_VOLUME = 16.0 * 16.0 * 16.0 * 15.0;

    /** Base classes whose {@code shouldRender} only adds the leash rule handled here. */
    private static final Set<Class<?>> PLAIN_SHOULD_RENDER = Set.of(EntityRenderer.class, LivingEntityRenderer.class,
            MobRenderer.class);
    private static final Map<Class<?>, Boolean> CULLABLE_RENDERERS = new IdentityHashMap<>();

    /** Section lookup and stamping, implemented by the LevelRenderer mixin. */
    public interface Sections {
        /** {@code null} when the view area has no section for these section coordinates. */
        SectionVisibilityStamp direct$sectionAt(int sectionX, int sectionY, int sectionZ);

        int direct$minBuildHeight();

        int direct$maxBuildHeight();
    }

    private EntitySectionCulling() {}

    /** Called once per {@code renderLevel}; stamping is deferred until the first entity needs it. */
    public static void beginFrame() {
        SectionVisibility.beginGeneration();
    }

    /** Marks the frame's visible sections. A list of a few thousand sections costs a field write each. */
    public static void stampIfNeeded(List<? extends SectionVisibilityStamp> visibleSections) {
        SectionVisibility.stampIfNeeded(visibleSections);
    }

    /** Entities that must never be culled by section visibility. */
    public static boolean alwaysVisible(Entity entity, EntityRenderer<?> renderer, boolean glowing, boolean outlined) {
        if (glowing || outlined || entity.noCulling || entity.shouldShowName() || entity instanceof FishingHook) return true;
        if (entity instanceof Leashable leashable && leashable.getLeashHolder() != null) return true;
        return renderer == null || !cullableRenderer(renderer.getClass());
    }

    /** True when the renderer's visibility rule is vanilla's box-in-frustum test (plus the leash rule). */
    static boolean cullableRenderer(Class<?> rendererClass) {
        Boolean cached = CULLABLE_RENDERERS.get(rendererClass);
        if (cached == null) {
            cached = !overridesShouldRender(rendererClass);
            CULLABLE_RENDERERS.put(rendererClass, cached);
        }
        return cached;
    }

    private static boolean overridesShouldRender(Class<?> rendererClass) {
        for (Class<?> type = rendererClass; type != null && type != Object.class; type = type.getSuperclass()) {
            if (PLAIN_SHOULD_RENDER.contains(type)) continue;
            try {
                for (Method method : type.getDeclaredMethods()) {
                    if (method.getName().equals("shouldRender") && method.getParameterCount() == 5
                            && method.getParameterTypes()[1] == Frustum.class) return true;
                }
            } catch (LinkageError | SecurityException error) {
                return true;
            }
        }
        return false;
    }

    /** Whether any section touched by the (inflated) culling box was visible this frame. */
    public static boolean anySectionVisible(AABB box, Sections sections) {
        if (box.hasNaN()) return true;
        double sizeX = box.maxX - box.minX, sizeY = box.maxY - box.minY, sizeZ = box.maxZ - box.minZ;
        if (!(sizeX * sizeY * sizeZ <= MAX_CHECKED_VOLUME)) return true;
        if (box.maxY < sections.direct$minBuildHeight() + 0.5 || box.minY > sections.direct$maxBuildHeight() - 0.5) return true;
        return anySectionVisible(box.minX - 0.5, box.minY - 0.5, box.minZ - 0.5,
                box.maxX + 0.5, box.maxY + 0.5, box.maxZ + 0.5, sections, SectionVisibility.generation());
    }

    static boolean anySectionVisible(double minX, double minY, double minZ, double maxX, double maxY, double maxZ,
                                     Sections sections, int visibleFrame) {
        int x0 = sectionCoord(minX), y0 = sectionCoord(minY), z0 = sectionCoord(minZ);
        int x1 = sectionCoord(maxX), y1 = sectionCoord(maxY), z1 = sectionCoord(maxZ);
        for (int x = x0; x <= x1; x++) {
            for (int z = z0; z <= z1; z++) {
                for (int y = y0; y <= y1; y++) {
                    SectionVisibilityStamp section = sections.direct$sectionAt(x, y, z);
                    // Unknown sections (outside the view area, or a wrapped slot) are not evidence of occlusion.
                    if (section == null || section.direct$visibleFrame() == visibleFrame) return true;
                }
            }
        }
        return false;
    }

    static int sectionCoord(double blockCoord) {
        return ((int) Math.floor(blockCoord)) >> 4;
    }

    /** Test hook. */
    static int currentFrame() {
        return SectionVisibility.generation();
    }
}
