package com.redondoguibi.direct.optimization;

import static org.junit.jupiter.api.Assertions.*;

import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Properties;
import java.util.Set;

import com.google.gson.JsonParser;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class OptimizationSettingsTest {
    @Test
    void everythingIsOnByDefaultAndUnknownMixinsNeverApply() {
        var settings = OptimizationSettings.resolve(new Properties(), id -> false);
        for (var feature : OptimizationSettings.Feature.values()) {
            assertTrue(feature.defaultEnabled, feature.key);
            assertTrue(settings.enabled(feature), feature.key);
        }
        assertTrue(settings.allowsMixin("SelectorMixin"));
        assertFalse(settings.allowsMixin("SomethingElseMixin"));
    }

    @Test
    void installedSourceModDisablesOnlyItsFeatures() {
        var settings = OptimizationSettings.resolve(new Properties(), "ferritecore"::equals);
        assertFalse(settings.enabled(OptimizationSettings.Feature.MULTIPART_DEDUPLICATION));
        assertFalse(settings.enabled(OptimizationSettings.Feature.EMPTY_NEIGHBOUR_TABLES));
        assertTrue(settings.enabled(OptimizationSettings.Feature.BIOME_TEMPERATURE));
        assertTrue(settings.decision(OptimizationSettings.Feature.MULTIPART_DEDUPLICATION).reason().contains("ferritecore"));
        var lithium = OptimizationSettings.resolve(new Properties(), "canary"::equals);
        assertFalse(lithium.enabled(OptimizationSettings.Feature.ENTITY_CLASS_MAP));
        assertTrue(lithium.enabled(OptimizationSettings.Feature.THREAD_PRIORITIES));
        assertFalse(OptimizationSettings.resolve(new Properties(), "smoothboot"::equals)
                .allowsMixin("IntegratedServerMixin"), "thread-priority mods own that change");
    }

    @Test
    void propertiesDisableSingleFeaturesOrEverything() {
        var properties = new Properties();
        properties.setProperty("modernfix.thread_priorities", "false");
        var settings = OptimizationSettings.resolve(properties, id -> false);
        assertFalse(settings.allowsMixin("UtilExecutorMixin"));
        assertFalse(settings.allowsMixin("IntegratedServerMixin"));
        assertTrue(settings.allowsMixin("BiomeTemperatureMixin"));
        properties.setProperty("enabled", "false");
        var off = OptimizationSettings.resolve(properties, id -> false);
        for (var feature : OptimizationSettings.Feature.values()) assertFalse(off.enabled(feature));
    }

    @Test
    void writesADefaultFileThatRoundTrips(@TempDir Path directory) throws Exception {
        var first = OptimizationSettings.load(directory, id -> false);
        Path file = directory.resolve(OptimizationSettings.FILE_NAME);
        assertTrue(Files.isRegularFile(file));
        Files.writeString(file, Files.readString(file).replace("lithium.entity_tracker=true", "lithium.entity_tracker=false"));
        var second = OptimizationSettings.load(directory, id -> false);
        assertTrue(first.enabled(OptimizationSettings.Feature.ENTITY_TRACKER));
        assertFalse(second.enabled(OptimizationSettings.Feature.ENTITY_TRACKER));
    }

    @Test
    void mixinConfigAndFeatureTableListTheSameMixins() throws Exception {
        Set<String> declared = new HashSet<>();
        try (var stream = getClass().getResourceAsStream("/direct.optimizations.mixins.json")) {
            assertNotNull(stream);
            var json = JsonParser.parseReader(new InputStreamReader(stream, StandardCharsets.UTF_8)).getAsJsonObject();
            for (String section : new String[] {"mixins", "client"})
                json.getAsJsonArray(section).forEach(element -> declared.add(element.getAsString()));
            assertEquals(OptimizationMixinPlugin.class.getName(), json.get("plugin").getAsString());
            assertFalse(json.get("required").getAsBoolean(), "an optimization must never block game start");
        }
        Set<String> owned = new HashSet<>();
        for (var feature : OptimizationSettings.Feature.values()) owned.addAll(feature.mixins);
        assertEquals(owned, declared);
        for (String mixin : declared) {
            assertNotNull(Class.forName("com.redondoguibi.direct.optimization.mixin." + mixin, false, getClass().getClassLoader()), mixin);
        }
    }

    @Test
    void systemPropertiesOverrideTheFileForAbRuns() {
        Properties file = new Properties();
        file.setProperty("sodium.fog_occlusion", "true");
        file.setProperty("iris.batched_entities", "false");
        var forced = OptimizationSettings.resolve(file, id -> false, key -> switch (key) {
            case "direct.opt.sodium.fog_occlusion" -> "false";
            case "direct.opt.iris.batched_entities" -> "true";
            default -> null;
        });
        assertFalse(forced.enabled(OptimizationSettings.Feature.FOG_OCCLUSION));
        assertTrue(forced.decision(OptimizationSettings.Feature.FOG_OCCLUSION).reason().contains("-Ddirect.opt.sodium.fog_occlusion"));
        assertTrue(forced.enabled(OptimizationSettings.Feature.BATCHED_ENTITIES));
        assertTrue(forced.allowsMixin("BufferSourceBatchingMixin"));
        // Without the switch the file's value holds (a 1.9.9 test build wrote the old default, false).
        var fromFile = OptimizationSettings.resolve(file, id -> false);
        assertFalse(fromFile.enabled(OptimizationSettings.Feature.BATCHED_ENTITIES));
        assertTrue(fromFile.decision(OptimizationSettings.Feature.BATCHED_ENTITIES).reason().contains("disabled in"));
        assertFalse(fromFile.allowsMixin("BufferSourceBatchingMixin"));
        // A switch never overrides an installed provider or conflicting mod.
        var withIris = OptimizationSettings.resolve(file, "iris"::equals, key -> "true");
        assertFalse(withIris.enabled(OptimizationSettings.Feature.BATCHED_ENTITIES));
        assertFalse(withIris.enabled(OptimizationSettings.Feature.FOG_OCCLUSION));
        assertFalse(OptimizationSettings.resolve(file, "raydiance"::equals).enabled(OptimizationSettings.Feature.FOG_OCCLUSION));
        // Packs may move water vertices: no fixed translucent order with a shader mod either.
        for (String shaders : new String[] {"raydiance", "iris", "oculus"})
            assertFalse(OptimizationSettings.resolve(file, shaders::equals).enabled(OptimizationSettings.Feature.TRANSLUCENT_SORT), shaders);
        // The master switch can be forced off too.
        var off = OptimizationSettings.resolve(file, id -> false, key -> key.equals("direct.opt.enabled") ? "false" : null);
        for (var feature : OptimizationSettings.Feature.values()) assertFalse(off.enabled(feature));
    }

    @Test
    void conflictsAndSharedMixins() {
        var flywheel = OptimizationSettings.resolve(new Properties(), "flywheel"::equals);
        assertFalse(flywheel.enabled(OptimizationSettings.Feature.ANIMATE_VISIBLE_TEXTURES));
        assertTrue(flywheel.decision(OptimizationSettings.Feature.ANIMATE_VISIBLE_TEXTURES).reason().contains("incompatible"));
        assertTrue(flywheel.enabled(OptimizationSettings.Feature.ENTITY_SECTION_CULLING));
        // The section stamp belongs to entity culling and to animation tracking: either one keeps it.
        assertTrue(flywheel.allowsMixin("RenderSectionVisibilityMixin"));
        assertFalse(flywheel.allowsMixin("SpriteTickerMixin"));
        Properties off = new Properties();
        off.setProperty("sodium.entity_culling", "false");
        var noCulling = OptimizationSettings.resolve(off, "flywheel"::equals);
        assertFalse(noCulling.allowsMixin("RenderSectionVisibilityMixin"));
        assertFalse(noCulling.allowsMixin("LevelRendererEntityCullingMixin"));
        var sodium = OptimizationSettings.resolve(new Properties(), "sodium"::equals);
        assertFalse(sodium.enabled(OptimizationSettings.Feature.ANIMATE_VISIBLE_TEXTURES));
        assertTrue(sodium.decision(OptimizationSettings.Feature.ANIMATE_VISIBLE_TEXTURES).reason().contains("already provided"));
        assertFalse(OptimizationSettings.resolve(new Properties(), "entity_model_features"::equals)
                .enabled(OptimizationSettings.Feature.MODEL_PART_LOOKUPS));
    }
}
