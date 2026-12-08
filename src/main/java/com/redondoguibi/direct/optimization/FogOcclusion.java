package com.redondoguibi.direct.optimization;

import com.mojang.blaze3d.shaders.FogShape;
import com.mojang.blaze3d.systems.RenderSystem;
import com.redondoguibi.direct.Direct;

import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.ShaderInstance;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceLocation;

/**
 * Sodium's fog occlusion ({@code performance.useFogOcclusion}), reimplemented on the vanilla 1.21.1 section list: a
 * chunk section is not drawn when every point its geometry can reach lies at or beyond the end of an opaque fog.
 *
 * <p>Why it is exact for the vanilla terrain shaders: each vertex gets {@code fog_distance(Position + ChunkOffset,
 * FogShape)} (length for a sphere, {@code max(length(xz), |y|)} for a cylinder), the fragment interpolates it, and
 * {@code linear_fog} returns {@code fogColor.rgb} once that distance reaches {@code FogEnd} with {@code fogColor.a == 1}.
 * Both distance functions are convex, so an interpolated value is never below the nearest point of the section's
 * box, expanded by the one block a block model may stick out. Every fragment of such a section would be painted the
 * fog colour; the sky behind it, drawn by vanilla with the same fog, shows instead. This is the case Sodium culls. Like
 * Iris with a shader pack, it is off with Raydiance (a pack or post-processing may read the depth of fogged terrain).
 *
 * <p>Where the fog ends at the render distance (Overworld, clear air) this only drops the ring of sections that
 * vanilla's chunk-level distance test keeps past it. In the Nether (fog end at half the render distance, at most 96
 * blocks) and under water (96 blocks or less) most of the visible sections are fully fogged.
 */
public final class FogOcclusion {
    /** Blocks a section's geometry may reach outside its 16-block box: model elements span -1..2 blocks per cell. */
    static final double MODEL_MARGIN = 1.0;
    /** Extra distance, as Sodium ({@code fogEnd + 0.5}): covers the float rounding of ChunkOffset in the shader. */
    static final double FOG_MARGIN = 0.5;
    /** A/B and diagnostics: {@code -Ddirect.fogOcclusionDebug=true} logs culled sections every 20 s. */
    private static final boolean DEBUG = Boolean.getBoolean("direct.fogOcclusionDebug");

    private FogOcclusion() {}

    /**
     * Pure test: whether the section whose origin is at {@code (relX, relY, relZ)} from the camera lies entirely at or
     * beyond {@code distance} under the fog shape (sphere or cylinder), including {@link #MODEL_MARGIN}.
     */
    static boolean beyond(double relX, double relY, double relZ, double distance, boolean sphere) {
        double dx = nearestToZero(relX - MODEL_MARGIN, relX + 16 + MODEL_MARGIN);
        double dy = nearestToZero(relY - MODEL_MARGIN, relY + 16 + MODEL_MARGIN);
        double dz = nearestToZero(relZ - MODEL_MARGIN, relZ + 16 + MODEL_MARGIN);
        double squared = distance * distance;
        if (sphere) return dx * dx + dy * dy + dz * dz >= squared;
        return dx * dx + dz * dz >= squared || Math.abs(dy) >= distance;
    }

    /** The coordinate of {@code [min, max]} closest to zero. */
    static double nearestToZero(double min, double max) {
        if (min > 0) return min;
        if (max < 0) return max;
        return 0;
    }

    /**
     * Pure: the culling distance for the current fog, or {@code NaN} when nothing may be culled (translucent fog, a fog
     * that starts at or after its end, as when a mod or {@code setupNoFog} disables it, or no finite end).
     */
    static double cullDistance(float fogStart, float fogEnd, float fogAlpha) {
        if (fogAlpha < 1.0f || !(fogStart < fogEnd) || !Float.isFinite(fogEnd) || fogEnd <= 0) return Double.NaN;
        return fogEnd + FOG_MARGIN;
    }

    // ---- Runtime (render thread) ----

    private static double limit = Double.NaN;
    private static boolean sphere, layerChecked, layerActive;
    private static RenderType layer;
    private static double cameraX, cameraY, cameraZ;
    private static long culled, considered, lastReport = System.nanoTime();

    private static boolean featureEnabled() {
        var settings = OptimizationMixinPlugin.settings();
        return settings != null && settings.enabled(OptimizationSettings.Feature.FOG_OCCLUSION);
    }

    /** Reads the fog the terrain is about to be drawn with; false when no section can be culled. */
    private static boolean readFog() {
        float[] color = RenderSystem.getShaderFogColor();
        limit = cullDistance(RenderSystem.getShaderFogStart(), RenderSystem.getShaderFogEnd(), color[3]);
        sphere = RenderSystem.getShaderFogShape() == FogShape.SPHERE;
        return !Double.isNaN(limit);
    }

    /**
     * Direct's GL terrain (solid and cutout layers, its own copies of the vanilla shaders): the culling distance for
     * this frame, or {@code NaN}. The fog is set up once before the terrain layers, so one read serves the three.
     */
    static double glTerrainLimit() {
        if (!featureEnabled() || !readFog()) return Double.NaN;
        return limit;
    }

    static boolean glTerrainSphere() { return sphere; }

    /**
     * Direct's DX12 terrain (its own HLSL, no shader pack): the culling distance for this frame, or {@code NaN}. That
     * shader measures the same distance (sphere or cylinder from the camera) and, past {@code fogParams.y}, returns
     * {@code lerp(color, fogColor, fogColor.a)}: the vanilla result. {@code multiplier} is the API fog-distance
     * multiplier the frame applies to start and end.
     */
    public static double dx12TerrainLimit(float multiplier) {
        report();
        if (!featureEnabled()) return Double.NaN;
        float[] color = RenderSystem.getShaderFogColor();
        limit = cullDistance(RenderSystem.getShaderFogStart() * multiplier, RenderSystem.getShaderFogEnd() * multiplier, color[3]);
        sphere = RenderSystem.getShaderFogShape() == FogShape.SPHERE;
        return limit;
    }

    public static boolean dx12TerrainSphere() { return sphere; }

    /** DX12 terrain: whether a section at this origin is entirely fogged for {@link #dx12TerrainLimit(float)}. */
    public static boolean hidesDx12(BlockPos origin, double camX, double camY, double camZ, double distance, boolean sphereShape) {
        return hidesGl(origin, camX, camY, camZ, distance, sphereShape);
    }

    /** GL terrain: whether a section at this origin is entirely fogged for {@link #glTerrainLimit()}. */
    static boolean hidesGl(BlockPos origin, double camX, double camY, double camZ, double distance, boolean sphereShape) {
        considered++;
        if (!beyond(origin.getX() - camX, origin.getY() - camY, origin.getZ() - camZ, distance, sphereShape)) return false;
        culled++;
        return true;
    }

    /** HEAD of LevelRenderer.renderSectionLayer: the vanilla loop of this layer is about to run. */
    public static void beginVanillaLayer(RenderType type, double x, double y, double z) {
        layer = type;
        cameraX = x;
        cameraY = y;
        cameraZ = z;
        layerChecked = false;
        layerActive = false;
        report();
    }

    /** Vanilla section loop: true when this section must be skipped (it would be painted the fog colour only). */
    public static boolean hidesVanilla(SectionRenderDispatcher.RenderSection section) {
        if (!layerChecked) {
            layerChecked = true;
            // Checked lazily: the render type's state (shader, fog) is set up after HEAD.
            layerActive = featureEnabled() && vanillaShaderFor(layer) && readFog();
        }
        if (!layerActive) return false;
        considered++;
        BlockPos origin = section.getOrigin();
        if (!beyond(origin.getX() - cameraX, origin.getY() - cameraY, origin.getZ() - cameraZ, limit, sphere)) return false;
        culled++;
        return true;
    }

    /** The shader bound for the layer must be the vanilla instance, and no resource pack may replace its files. */
    private static boolean vanillaShaderFor(RenderType type) {
        ShaderInstance expected;
        String name;
        if (type == RenderType.solid()) { expected = GameRenderer.getRendertypeSolidShader(); name = "rendertype_solid"; }
        else if (type == RenderType.cutoutMipped()) { expected = GameRenderer.getRendertypeCutoutMippedShader(); name = "rendertype_cutout_mipped"; }
        else if (type == RenderType.cutout()) { expected = GameRenderer.getRendertypeCutoutShader(); name = "rendertype_cutout"; }
        else if (type == RenderType.translucent()) { expected = GameRenderer.getRendertypeTranslucentShader(); name = "rendertype_translucent"; }
        else if (type == RenderType.tripwire()) { expected = GameRenderer.getRendertypeTripwireShader(); name = "rendertype_tripwire"; }
        else return false;
        return expected != null && RenderSystem.getShader() == expected && unchangedByResourcePacks(expected, name);
    }

    private static final java.util.Map<String, Boolean> checkedFiles = new java.util.HashMap<>();
    private static Object checkedReload;

    /** Same rule as the GL terrain: the top copy of the shader files must be byte-identical to vanilla's. */
    private static boolean unchangedByResourcePacks(ShaderInstance current, String name) {
        // A resource reload creates new shader instances: start over then.
        Object reload = GameRenderer.getRendertypeSolidShader();
        if (reload != checkedReload) {
            checkedReload = reload;
            checkedFiles.clear();
        }
        return checkedFiles.computeIfAbsent(name, key -> {
            String[] files = {"shaders/core/" + key + ".json", "shaders/core/" + key + ".vsh", "shaders/core/" + key + ".fsh",
                    "shaders/include/fog.glsl"};
            String reason = vanillaFiles(files);
            if (reason != null) Direct.LOGGER.info("Direct fog occlusion stays off for {}: {}", key, reason);
            return reason == null;
        });
    }

    /** @return null when every file is vanilla's, else why not. */
    static String vanillaFiles(String[] files) {
        var resources = Minecraft.getInstance().getResourceManager();
        for (String file : files) {
            var stack = resources.getResourceStack(ResourceLocation.withDefaultNamespace(file));
            if (stack.isEmpty()) return file + " is missing";
            if (!"vanilla".equals(stack.get(0).sourcePackId())) return file + " has no vanilla copy";
            if (stack.size() > 1) {
                var top = stack.get(stack.size() - 1);
                try (var base = stack.get(0).open(); var over = top.open()) {
                    if (!java.util.Arrays.equals(base.readAllBytes(), over.readAllBytes()))
                        return file + " is replaced by resource pack '" + top.sourcePackId() + "'";
                } catch (java.io.IOException exception) {
                    return file + " could not be compared (" + exception.getMessage() + ")";
                }
            }
        }
        return null;
    }

    private static void report() {
        if (!DEBUG || System.nanoTime() - lastReport < 20_000_000_000L) return;
        lastReport = System.nanoTime();
        Direct.LOGGER.info("Direct fog occlusion: {} of {} section draws skipped in 20 s (fog end {}, {})", culled, considered,
                Double.isNaN(limit) ? "n/a" : String.format(java.util.Locale.ROOT, "%.1f", limit - FOG_MARGIN),
                sphere ? "sphere" : "cylinder");
        culled = considered = 0;
    }
}
