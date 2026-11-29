package com.redondoguibi.raydiance.client.render;

import static org.junit.jupiter.api.Assertions.*;

import com.redondoguibi.raydiance.client.shaders.PackRepository;
import com.redondoguibi.raydiance.client.shaders.ShaderSourceLoader;
import java.nio.file.Path;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/** Reads Solaris with Raydiance's real loaders and checks the native uniform contract. */
class SolarisPackTest {
    private final Path root = Path.of(System.getProperty("solaris.root"));

    @Test
    void manifestLoadsWithinTheNativeLimits() throws Exception {
        var pack = PackRepository.read(root, "solaris");
        assertEquals("Solaris", pack.title());
        assertNull(pack.composite(), "Solaris is DX12-only: no GLSL composite");
        assertTrue(pack.shaderOptions().size() <= 32, "NativeShaderPacks accepts at most 32 controls");
        for (String key : NativeShaderPacks.KEYS) assertTrue(pack.options().containsKey(key), "Missing engine default: " + key);
        assertEquals(6, pack.presets().size());
    }

    @Test
    void everyControlMapsToItsNativeFloatAndIsUsed() throws Exception {
        var pack = PackRepository.read(root, "solaris");
        String source = new ShaderSourceLoader(root.resolve("solaris")).load("direct.hlsl");
        for (int i = 0; i < pack.shaderOptions().size(); i++) {
            var option = pack.shaderOptions().get(i);
            // NativeShaderPacks writes control i to uniforms[32 + i].
            assertTrue(source.contains("#define " + option.uniform() + " val(" + (32 + i) + ")"),
                    "Control " + option.key() + " must be float " + (32 + i));
            long uses = Pattern.compile("\\b" + option.uniform() + "\\b").matcher(source).results().count();
            assertTrue(uses >= 2, "Unused control: " + option.key());
        }
    }
}
