package com.redondoguibi.direct.optimization;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.function.Predicate;

/**
 * Early (pre-mixin) switches for Direct's general game optimizations. NeoForge's ModConfigSpec
 * loads after classes are transformed, so these live in {@code config/direct-optimizations.properties}.
 * A feature is skipped when the mod it was modelled on (or a port of it) is installed, so the
 * same code path is never patched twice. No Minecraft classes are referenced here.
 */
public final class OptimizationSettings {
    public static final String FILE_NAME = "direct-optimizations.properties";

    /** Each feature names its inspiration, the mods that already provide it and its mixins. */
    public enum Feature {
        BIOME_TEMPERATURE("lithium.biome_temperature", "Lithium world.temperature_cache",
                "Computes biome temperatures directly instead of through a per-thread 1024-entry cache.",
                List.of("lithium", "canary", "radium", "modernfix"), "BiomeTemperatureMixin"),
        ENTITY_CLASS_MAP("lithium.entity_class_map", "Lithium collections.entity_by_type / entity_filtering",
                "Identity map for per-class entity lists; repeated lookups skip the class check and lambda.",
                List.of("lithium", "canary", "radium"), "ClassInstanceMultiMapMixin"),
        ENTITY_TRACKER("lithium.entity_tracker", "Lithium alloc.entity_tracker",
                "Entity trackers keep their players in a fastutil identity set.",
                List.of("lithium", "canary", "radium"), "TrackedEntityMixin"),
        THREAD_PRIORITIES("modernfix.thread_priorities", "ModernFix perf.thread_priorities",
                "Background workers and the integrated server run below the render thread's priority.",
                List.of("modernfix", "smoothboot", "threadtweak"), "UtilExecutorMixin", "IntegratedServerMixin"),
        BLOCKSTATE_CACHE_ARRAYS("modernfix.blockstate_cache_arrays", "ModernFix perf.cache_blockstate_cache_arrays",
                "Block-state cache construction reuses enum arrays instead of copying them per state.",
                List.of("modernfix"), "BlockStateCacheMixin"),
        EMPTY_NEIGHBOUR_TABLES("modernfix.empty_neighbour_tables", "ModernFix perf.mojang_registry_size",
                "States without properties share one empty neighbour table.",
                List.of("modernfix", "ferritecore"), "StateHolderMixin"),
        MULTIPART_DEDUPLICATION("ferritecore.multipart_deduplication",
                "FerriteCore cacheMultipartPredicates / multipartDeduplication",
                "Multipart block models (fences, walls, panes, redstone) are shared across identical states.",
                List.of("ferritecore", "modernfix"),
                "SelectorMixin", "MultiPartBuilderMixin", "MultiPartBakedModelMixin", "ModelBakeryMixin"),
        ENTITY_SECTION_CULLING("sodium.entity_culling", "Sodium SodiumWorldRenderer.isEntityVisible",
                "Entities whose box touches no visible chunk section (behind terrain, in caves) are not rendered.",
                List.of("sodium", "embeddium", "rubidium"),
                "LevelRendererEntityCullingMixin", "RenderSectionVisibilityMixin", "ViewAreaAccessor"),
        SOLID_NEIGHBOUR_FACES("sodium.solid_neighbour_faces", "Sodium BlockOcclusionCache",
                "Chunk meshing hides faces against solid full cubes without the occlusion cache lookup and allocation.",
                List.of("moreculling"), "BlockFaceCullingMixin"),
        FLAT_GUI_ITEMS("modernfix.flat_gui_items", "ModernFix perf.faster_item_rendering",
                "Flat items in inventories skip their edge quads, which are invisible when viewed head-on.",
                List.of("modernfix"),
                "ItemRendererFlatGuiMixin", "SimpleBakedModelGuiQuadsMixin", "GameRendererLevelScopeMixin"),
        MODEL_PART_LOOKUPS("embeddium.model_part_lookups", "Embeddium features.render.entity.remove_streams",
                "Animated mob models look up bones and reset parts without building streams every frame.",
                List.of("embeddium"), List.of("entity_model_features"), "HierarchicalModelMixin", "ModelPartMixin"),
        ANIMATE_VISIBLE_TEXTURES("sodium.animate_visible_textures", "Sodium features.textures.animations.tracking",
                "Animated block textures (water, lava, fire, portals) upload frames only while something on screen uses them.",
                List.of("sodium", "embeddium", "rubidium"), List.of("flywheel"),
                "SpriteContentsAnimationMixin", "AnimatedTextureAccessor", "FrameInfoAccessor", "SpriteTickerMixin",
                "TextureAtlasAnimationMixin", "LevelRendererSectionsAccessor", "SectionCompilerAnimationMixin",
                "BufferUploaderAnimationMixin", "GameRendererAnimationFrameMixin",
                "RenderSectionVisibilityMixin", "ViewAreaAccessor"),
        GRAPH_ANGLE_CULLING("sodium.angle_occlusion", "Sodium OcclusionCuller.getAngleVisibilityMask",
                "The chunk visibility search drops straight paths through sections that no line of sight can follow.",
                List.of("sodium", "embeddium", "rubidium"), "SectionOcclusionGraphAngleMixin"),
        AMBIENT_PARTICLE_BIOMES("direct.ambient_particle_biomes", "Direct (biome palette check before the lookup)",
                "The random ambient-particle ticks around the player skip the biome lookup where no nearby chunk section"
                        + " can hold a biome with ambient particles (most of the Overworld).",
                List.of(), "ClientLevelAmbientParticleMixin", "LevelChunkSectionAmbientMixin"),
        SKY_FOG_BIOMES("badoptimizations.sky_color_cache", "BadOptimizations sky colour cache (exact variant)",
                "Sky and fog colour reuse the biome of each of their 216 sampled cells until a client chunk changes.",
                List.of("badoptimizations"), "BiomeManagerSkyColorMixin", "ClientChunkStorageBiomeEpochMixin",
                "LevelChunkBiomeEpochMixin", "ClientLevelBiomeEpochMixin"),
        BIOME_TINT_SAMPLES("sodium.biome_blend_samples", "Sodium BiomeColorCache (sampling part)",
                "Biome colour blending during chunk meshing reuses the biome of each sampled position (25 per block at"
                        + " blend radius 2) until a client chunk changes; the blend is unchanged.",
                List.of("sodium", "embeddium", "rubidium"), "ClientLevelBlockTintMixin", "ClientChunkStorageBiomeEpochMixin",
                "LevelChunkBiomeEpochMixin", "ClientLevelBiomeEpochMixin"),
        GL_TERRAIN("direct.gl_terrain", "Sodium chunk renderer (compact vertices, block-face culling, multi-draw)",
                "While the DX12 terrain is off, solid and cutout blocks are drawn from compact vertices in one buffer:"
                        + " groups of quads facing away from the camera are never submitted, and each layer is one"
                        + " indirect multi-draw instead of one draw per chunk section. Needs OpenGL 4.3; stays off when"
                        + " a resource pack replaces the terrain shaders.",
                List.of("sodium", "embeddium", "rubidium"), "LevelRendererGlTerrainMixin",
                "SectionCompilerGlTerrainMixin", "VertexBufferGlTerrainMixin", "MeshDataGlTerrainMixin",
                "CompiledSectionGlTerrainMixin", "RenderSectionGlTerrainMixin"),
        FOG_OCCLUSION("sodium.fog_occlusion", "Sodium performance.useFogOcclusion",
                "Chunk sections whose every block lies beyond the end of an opaque fog are not drawn: vanilla would paint"
                        + " them in the fog colour only. Large gain in the Nether, under water and in other close fogs. Only"
                        + " with the vanilla terrain shaders; off with Raydiance, as Iris turns it off with a shader pack.",
                List.of("sodium", "embeddium", "rubidium"), List.of("raydiance", "iris", "oculus"),
                "LevelRendererFogOcclusionMixin"),
        BATCHED_ENTITIES("iris.batched_entities", "Iris batchedentityrendering (FullyBufferedMultiBufferSource)",
                "Experimental, off by default. Entities and block entities keep one buffer per render type and draw each"
                        + " type once (opaque, then decals, then translucent, in the order each model used them) instead of"
                        + " one draw every time the next model switches texture. Name tags keep vanilla's order against"
                        + " the entities they cover (-Ddirect.batchingTagOrder=false draws them after every entity;"
                        + " -Ddirect.batchingTagSlack=0 also darkens the top of their own entity's head, pixel-exact). Between"
                        + " the batched draws the program and textures stay bound and repeated uniforms, sampler units and"
                        + " texture filters are not sent again (-Ddirect.batchingKeepState=false sends them as vanilla).",
                List.of("iris", "oculus", "immediatelyfast"), List.of(), false,
                "BufferSourceBatchingMixin", "LevelRendererBatchingMixin", "BufferBuilderVerticesAccessor",
                "ShaderInstanceBatchedStateMixin", "UniformBatchedStateMixin", "AbstractTextureBatchedStateMixin"),
        TRANSLUCENT_SORT("sodium.translucent_sort", "Sodium translucency sorting (sort types NONE and STATIC_NORMAL_RELATIVE)",
                "Chunk sections whose translucent faces all lie on one plane (a sea or lake surface) or on parallel planes"
                        + " get, when they are built, an order that is right from every camera position, and are never"
                        + " re-sorted: vanilla re-sorts up to 15 sections per block the camera moves, whatever they hold."
                        + " Only with the vanilla translucent shader; off with Raydiance, as with Iris (packs may move water).",
                List.of("sodium", "embeddium", "rubidium"), List.of("raydiance", "iris", "oculus"),
                "SectionCompilerTranslucentSortMixin", "RenderSectionTranslucentSortMixin", "CompiledSectionSortAccessor",
                "LevelRendererTranslucentSortMixin"),
        RADIX_QUAD_SORT("direct.radix_quad_sort", "Sodium translucency sorting (radix sort of quad distances)",
                "Translucent quads (entities, items, water and glass in chunks) are put in back-to-front order with a"
                        + " radix sort instead of a comparator merge sort. The order is exactly vanilla's, ties included.",
                List.of(), "VertexSortingRadixMixin"),
        MODEL_CUBE_CORNERS("direct.model_cube_corners", "Sodium/Embeddium entity model cuboids (shared corner transform)",
                "Entity and block-entity model cubes transform their 8 corners once instead of their 24 vertices. The"
                        + " vertices written are identical.",
                List.of("sodium", "embeddium", "rubidium"), List.of("entity_model_features"), "ModelCubeCornersMixin"),
        ENTITY_COLLISIONS("lithium.entity_collisions", "Lithium EntityClassGroup MINECART_BOAT_LIKE_COLLISION",
                "Moving entities skip the scan of nearby mobs for hard collisions when no boat, shulker or other entity that"
                        + " can be collided with is in range (each chunk section counts them). The result is"
                        + " vanilla's empty list. Server and client.",
                List.of("lithium", "canary", "radium"), "CommonLevelAccessorCollisionMixin", "EntitySectionCollisionMixin",
                "LevelEntityGetterInvoker", "LevelEntityGetterAdapterAccessor"),
        SAMPLER_LOCATIONS("immediatelyfast.sampler_locations", "ImmediatelyFast / Sodium shader sampler location cache",
                "Applying a shader uses the sampler locations stored when it was linked instead of asking the driver for"
                        + " each one again before every draw setup.",
                List.of("immediatelyfast"), "ShaderInstanceSamplerLocationMixin"),
        DX12_UNUSED_GL("direct.dx12_unused_gl", "Direct (DX12-only presentation)",
                "While DX12 alone draws and shows the frame (a shader pack or DX12 effect is in use), OpenGL no longer"
                        + " receives the program binds, uniform values, render-type texture filters and immediate vertex"
                        + " uploads that only fed its own draws, which are cancelled. The DX12 image is unchanged.",
                List.of(), "ShaderInstanceUnusedGlMixin", "UniformUnusedGlMixin", "VertexBufferUnusedGlMixin",
                "VertexFormatImmediateAccessor", "AbstractTextureUnusedGlMixin", "GlStateManagerUnusedGlMixin");

        public final String key;
        public final String inspiration;
        public final String description;
        public final List<String> providedBy;
        /** Mods that rewrite the same structures in an incompatible way. */
        public final List<String> conflictsWith;
        public final List<String> mixins;
        /** Experimental features stay off until enabled in the file or with {@code -Ddirect.opt.<key>=true}. */
        public final boolean defaultEnabled;

        Feature(String key, String inspiration, String description, List<String> providedBy, String... mixins) {
            this(key, inspiration, description, providedBy, List.of(), true, mixins);
        }

        Feature(String key, String inspiration, String description, List<String> providedBy,
                List<String> conflictsWith, String... mixins) {
            this(key, inspiration, description, providedBy, conflictsWith, true, mixins);
        }

        Feature(String key, String inspiration, String description, List<String> providedBy,
                List<String> conflictsWith, boolean defaultEnabled, String... mixins) {
            this.key = key;
            this.inspiration = inspiration;
            this.description = description;
            this.providedBy = providedBy;
            this.conflictsWith = conflictsWith;
            this.defaultEnabled = defaultEnabled;
            this.mixins = List.of(mixins);
        }
    }

    /** JVM switch that overrides one key of the file for A/B runs, e.g. {@code -Ddirect.opt.sodium.fog_occlusion=false}. */
    public static final String SYSTEM_PREFIX = "direct.opt.";

    /** Why a feature is on or off; {@code null} reason means enabled. */
    public record Decision(boolean enabled, String reason) {}

    private final Map<Feature, Decision> decisions;
    private final boolean masterEnabled;

    private OptimizationSettings(Map<Feature, Decision> decisions, boolean masterEnabled) {
        this.decisions = Collections.unmodifiableMap(decisions);
        this.masterEnabled = masterEnabled;
    }

    /** Pure decision logic: properties plus a loaded-mod test, no file system. */
    public static OptimizationSettings resolve(Properties properties, Predicate<String> modLoaded) {
        return resolve(properties, modLoaded, key -> null);
    }

    /**
     * Same, with {@code systemProperty} answering {@code direct.opt.<key>} (and {@code direct.opt.enabled}) ahead of the
     * file, so an A/B run needs no edit of the user's configuration.
     */
    public static OptimizationSettings resolve(Properties properties, Predicate<String> modLoaded,
            java.util.function.Function<String, String> systemProperty) {
        String forcedMaster = systemProperty.apply(SYSTEM_PREFIX + "enabled");
        boolean master = Boolean.parseBoolean((forcedMaster != null ? forcedMaster : properties.getProperty("enabled", "true")).trim());
        Map<Feature, Decision> decisions = new EnumMap<>(Feature.class);
        for (Feature feature : Feature.values()) {
            String forced = systemProperty.apply(SYSTEM_PREFIX + feature.key);
            String value = (forced != null ? forced : properties.getProperty(feature.key, Boolean.toString(feature.defaultEnabled))).trim();
            if (!master) {
                decisions.put(feature, new Decision(false, "all Direct optimizations disabled (enabled=false)"));
            } else if (!Boolean.parseBoolean(value)) {
                decisions.put(feature, new Decision(false, forced != null ? "disabled with -D" + SYSTEM_PREFIX + feature.key
                        : feature.defaultEnabled ? "disabled in " + FILE_NAME : "experimental, off by default (enable in "
                        + FILE_NAME + " or with -D" + SYSTEM_PREFIX + feature.key + "=true)"));
            } else {
                String provider = feature.providedBy.stream().filter(modLoaded).findFirst().orElse(null);
                String conflict = feature.conflictsWith.stream().filter(modLoaded).findFirst().orElse(null);
                if (provider != null) {
                    decisions.put(feature, new Decision(false, "already provided by installed mod '" + provider + "'"));
                } else if (conflict != null) {
                    decisions.put(feature, new Decision(false, "incompatible with installed mod '" + conflict + "'"));
                } else {
                    decisions.put(feature, new Decision(true, null));
                }
            }
        }
        return new OptimizationSettings(decisions, master);
    }

    /** Reads (creating with defaults when absent) the properties file. I/O failures keep defaults. */
    public static OptimizationSettings load(Path configDirectory, Predicate<String> modLoaded) {
        Properties properties = new Properties();
        Path file = configDirectory.resolve(FILE_NAME);
        try {
            if (Files.isRegularFile(file)) {
                try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                    properties.load(reader);
                }
            } else {
                writeDefaults(file);
            }
        } catch (IOException | RuntimeException ignored) {
            // Defaults (everything on, subject to installed-mod checks) remain in effect.
        }
        return resolve(properties, modLoaded, System::getProperty);
    }

    static void writeDefaults(Path file) throws IOException {
        Files.createDirectories(file.getParent());
        try (Writer writer = Files.newBufferedWriter(file, StandardCharsets.UTF_8)) {
            writer.write("# Direct general game optimizations. Restart Minecraft after editing.\n");
            writer.write("# Each one is skipped automatically when the mod it is modelled on is installed.\n");
            writer.write("enabled=true\n");
            for (Feature feature : Feature.values()) {
                writer.write("\n# " + feature.description + "\n# Inspired by: " + feature.inspiration + "\n");
                writer.write(feature.key + "=" + feature.defaultEnabled + "\n");
            }
        }
    }

    public boolean masterEnabled() { return masterEnabled; }
    public Decision decision(Feature feature) { return decisions.get(feature); }
    public boolean enabled(Feature feature) { return decisions.get(feature).enabled(); }

    /**
     * Mixin class simple name → whether it may apply: some enabled feature lists it (shared helpers,
     * such as the section visibility stamp, belong to several). Unknown mixins are never applied.
     */
    public boolean allowsMixin(String simpleName) {
        for (Feature feature : Feature.values()) if (feature.mixins.contains(simpleName) && enabled(feature)) return true;
        return false;
    }
}
