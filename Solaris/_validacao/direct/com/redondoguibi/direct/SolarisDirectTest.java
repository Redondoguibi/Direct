package com.redondoguibi.direct;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.nio.*;
import java.nio.file.*;
import java.util.*;
import java.util.regex.*;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.*;
import org.lwjgl.glfw.GLFW;
import org.lwjgl.opengl.*;
import org.lwjgl.system.MemoryStack;

/**
 * Compiles Solaris with Direct's real D3D12 world-pass path and renders day, dusk, night, rain,
 * underwater, every quality, every tone curve and every preset over terrain + sky. Never launches
 * Minecraft. The uniform layout mirrors Raydiance's NativeShaderPacks.render.
 */
@Tag("graphics")
@EnabledOnOs(OS.WINDOWS)
class SolarisDirectTest {
    private static final String[] KEYS = {"saturation", "contrast", "brightness", "exposure", "gamma", "temperature", "vignette", "strength",
            "bloom", "bloomThreshold", "atmosphere", "contactShadows", "ssao", "godRays", "sharpen", "toneMapping", "fogDistance", "water",
            "reflections", "wind", "materialSpecular", "materialWetness", "materialEmissive", "waterAbsorption"};
    private static final Pattern INCLUDE = Pattern.compile("^\\s*#\\s*include\\s+\"([^\"]+)\"\\s*$");
    private final Path pack = Path.of(System.getProperty("solaris.root"), "solaris");
    private long window, device, colorObject, depthObject;
    private int color, depth, width, height;
    private long frame;

    @AfterEach
    void close() {
        GL11.glFinish();
        if (colorObject != 0) WGLNVDXInterop.wglDXUnregisterObjectNV(device, colorObject);
        if (depthObject != 0) WGLNVDXInterop.wglDXUnregisterObjectNV(device, depthObject);
        if (device != 0) WGLNVDXInterop.wglDXCloseDeviceNV(device);
        NativeDx12.shutdownInterop();
        if (color != 0) GL11.glDeleteTextures(color);
        if (depth != 0) GL11.glDeleteTextures(depth);
        GL.setCapabilities(null);
        GLFW.glfwDestroyWindow(window);
        GLFW.glfwTerminate();
    }

    @Test
    void rendersEveryScenarioAndPresetWithIdentityAtZeroStrength() throws Exception {
        open(320, 180);
        NativeDx12.configureWorldPasses(new String[]{expand(pack.resolve("direct.hlsl"), 0)});
        JsonObject manifest = manifest();
        ByteBuffer input = terrainOnly();
        int center = ((height / 2) * width + width / 2) * 4, corner = (4 * width + 4) * 4;
        assertEquals(255, Byte.toUnsignedInt(input.get(center + 3)), "baseline terrain must be visible");

        float[] zero = uniforms(manifest, null, new Vector3f(0, .6f, -.8f), 0, 0, 1);
        zero[7] = 0;
        ByteBuffer identity = world(zero);
        for (int i = 0; i < width * height * 4; i++)
            assertEquals(input.get(i), identity.get(i), "Strength 0 must be an exact identity at byte " + i);

        Map<String, float[]> scenarios = new LinkedHashMap<>();
        scenarios.put("day", uniforms(manifest, null, new Vector3f(0, .6f, -.8f), 0, 0, 1));
        scenarios.put("sun-in-view", uniforms(manifest, null, new Vector3f(0, .15f, -.99f), 0, 0, 1));
        scenarios.put("dusk", uniforms(manifest, null, new Vector3f(.95f, .04f, -.3f), 0, 0, 1));
        scenarios.put("night", uniforms(manifest, null, new Vector3f(0, -.7f, .7f), 0, 0, 1));
        scenarios.put("rain", uniforms(manifest, null, new Vector3f(0, .6f, -.8f), 1, 0, 1));
        scenarios.put("underwater", uniforms(manifest, null, new Vector3f(0, .6f, -.8f), 0, 1, 1));
        scenarios.put("underground", uniforms(manifest, null, new Vector3f(0, .6f, -.8f), 0, 0, 0));
        for (int quality = 0; quality <= 2; quality++) {
            float[] u = uniforms(manifest, null, new Vector3f(0, .15f, -.99f), 0, 0, 1);
            u[142] = quality;
            u[143] = 1;
            scenarios.put("quality-" + quality, u);
        }
        for (int curve = 0; curve <= 2; curve++) {
            float[] u = uniforms(manifest, null, new Vector3f(0, .6f, -.8f), 0, 0, 1);
            u[32 + optionIndex(manifest, "tonemapCurve")] = curve;
            scenarios.put("curve-" + curve, u);
        }
        for (var preset : manifest.getAsJsonArray("presets"))
            scenarios.put("preset-" + preset.getAsJsonObject().get("name").getAsString(),
                    uniforms(manifest, preset.getAsJsonObject(), new Vector3f(0, .15f, -.99f), 0, 0, 1));

        ByteBuffer day = null;
        for (var entry : scenarios.entrySet()) {
            ByteBuffer out = world(entry.getValue());
            int changed = 0;
            for (int i = 0; i < width * height; i++) {
                assertEquals(input.get(i * 4 + 3), out.get(i * 4 + 3), entry.getKey() + ": alpha must be preserved");
                for (int c = 0; c < 3; c++) if (input.get(i * 4 + c) != out.get(i * 4 + c)) changed++;
            }
            System.out.printf(Locale.ROOT, "scenario=%s changedChannels=%d center=%s sky=%s%n", entry.getKey(), changed, rgb(out, center), rgb(out, corner));
            if (!entry.getKey().equals("preset-Neutro")) assertTrue(changed > 0, entry.getKey() + " must change the image");
            if (entry.getKey().equals("day")) day = out;
        }
        assertNotNull(day);
        // The cleared background is sky (depth 1): Solaris paints a daylight sky there.
        assertTrue(Byte.toUnsignedInt(day.get(corner + 2)) > Byte.toUnsignedInt(day.get(corner)), "day sky must be blue-dominant");
        assertEquals(GL11.GL_NO_ERROR, GL11.glGetError());
    }

    @Test
    void measuresTheWorldPassAt1080p() throws Exception {
        open(1920, 1080);
        JsonObject manifest = manifest();
        String identity = """
                Texture2D<float4> DirectInput:register(t0);
                float4 main(float4 p:SV_Position):SV_Target0{return DirectInput.Load(int3((int2)p.xy,0));}
                """;
        NativeDx12.configureWorldPasses(new String[]{identity});
        double bridge = time(uniforms(manifest, null, new Vector3f(0, .15f, -.99f), 0, 0, 1));
        System.out.printf(Locale.ROOT, "identityPass wallP50=%.3f ms (copies + bridge)%n", bridge);
        // Reference: the Lus pack already in use, same harness, its own defaults.
        Path lus = pack.getParent().getParent().getParent().resolve("Direct Group/Lus/lus");
        if (Files.isRegularFile(lus.resolve("direct.hlsl"))) {
            JsonObject lusManifest = JsonParser.parseString(Files.readString(lus.resolve("raydiance.json"))).getAsJsonObject();
            NativeDx12.configureWorldPasses(new String[]{Files.readString(lus.resolve("direct.hlsl"))});
            for (int quality = 0; quality <= 2; quality++) {
                float[] u = uniforms(lusManifest, null, new Vector3f(0, .15f, -.99f), 0, 0, 1);
                u[142] = quality;
                double wall = time(u);
                System.out.printf(Locale.ROOT, "reference=Lus quality=%d wallP50=%.3f ms cost~%.3f ms%n", quality, wall, wall - bridge);
            }
        }
        NativeDx12.configureWorldPasses(new String[]{expand(pack.resolve("direct.hlsl"), 0)});
        // Per-feature cost: everything off, then one effect at a time (Equilibrado values).
        float[] off = uniforms(manifest, null, new Vector3f(0, .15f, -.99f), 0, 0, 1);
        for (int key : new int[]{8, 11, 12, 13, 14}) off[key] = 0;
        for (String key : new String[]{"skyIntensity", "clouds", "fogDensity", "sunLight", "lensFlare", "chromatic", "filmGrain", "wetLook", "shadowLift", "vibrance"})
            off[32 + optionIndex(manifest, key)] = 0;
        off[15] = 0;
        double base = time(off);
        System.out.printf(Locale.ROOT, "feature=all-off wallP50=%.3f ms cost~%.3f ms%n", base, base - bridge);
        Map<String, float[]> features = new LinkedHashMap<>();
        float[] defaults = uniforms(manifest, null, new Vector3f(0, .15f, -.99f), 0, 0, 1);
        for (int key : new int[]{8, 11, 12, 13, 14, 15}) {
            float[] u = off.clone();
            u[key] = defaults[key];
            features.put(KEYS[key], u);
        }
        for (String key : new String[]{"skyIntensity", "fogDensity", "sunLight", "lensFlare"}) {
            float[] u = off.clone();
            u[32 + optionIndex(manifest, key)] = defaults[32 + optionIndex(manifest, key)];
            features.put(key, u);
        }
        float[] clouds = off.clone();
        clouds[32 + optionIndex(manifest, "skyIntensity")] = defaults[32 + optionIndex(manifest, "skyIntensity")];
        clouds[32 + optionIndex(manifest, "clouds")] = 1;
        features.put("skyIntensity+clouds", clouds);
        for (var entry : features.entrySet()) {
            double wall = time(entry.getValue());
            System.out.printf(Locale.ROOT, "feature=%s wallP50=%.3f ms extra~%.3f ms%n", entry.getKey(), wall, wall - base);
        }
        for (var preset : manifest.getAsJsonArray("presets")) {
            var object = preset.getAsJsonObject();
            double wall = time(uniforms(manifest, object, new Vector3f(0, .15f, -.99f), 0, 0, 1));
            System.out.printf(Locale.ROOT, "preset=%s quality=%s wallP50=%.3f ms solarisCost~%.3f ms%n",
                    object.get("name").getAsString(), object.get("quality"), wall, wall - bridge);
        }
    }

    private double time(float[] u) {
        double[] samples = new double[40];
        for (int i = 0; i < 50; i++) {
            terrain();
            long start = System.nanoTime();
            assertEquals(0, NativeDx12.renderWorldInterop(u, frame));
            assertTrue(NativeDx12.waitInteropFrame(frame + 1));
            if (i >= 10) samples[i - 10] = (System.nanoTime() - start) / 1e6;
            NativeDx12.signalInteropFence(frame + 1);
            frame++;
        }
        Arrays.sort(samples);
        return samples[20];
    }

    private void open(int w, int h) {
        width = w;
        height = h;
        System.load(Path.of("build/generated/nativeResources/META-INF/native/windows-x86_64/direct_renderer.dll").toAbsolutePath().toString());
        assertTrue(GLFW.glfwInit());
        GLFW.glfwDefaultWindowHints();
        GLFW.glfwWindowHint(GLFW.GLFW_VISIBLE, GLFW.GLFW_FALSE);
        window = GLFW.glfwCreateWindow(32, 32, "Solaris DX12 validation", 0, 0);
        assertNotEquals(0, window);
        GLFW.glfwMakeContextCurrent(window);
        GL.createCapabilities();
        long[] handles = NativeDx12.initializeInterop(w, h, true, 16, 8, 64);
        device = WGLNVDXInterop.wglDXOpenDeviceNV(handles[0]);
        assertNotEquals(0, device);
        color = GL11.glGenTextures();
        depth = GL11.glGenTextures();
        colorObject = register(handles[1], color);
        depthObject = register(handles[4], depth);
        ByteBuffer atlas = ByteBuffer.allocateDirect(32 * 32 * 4);
        for (int y = 0; y < 32; y++) for (int x = 0; x < 32; x++)
            atlas.put((byte) (60 + (x * 19 + y * 11) % 150)).put((byte) (90 + (x * 7 + y * 23) % 120)).put((byte) (40 + (x * 31 + y * 3) % 90)).put((byte) 255);
        atlas.flip();
        NativeDx12.updateTerrainAtlas(new ByteBuffer[]{atlas}, 32, 32, false, 1);
        ByteBuffer light = ByteBuffer.allocateDirect(1024);
        for (int i = 0; i < 256; i++) light.putInt(-1);
        light.flip();
        NativeDx12.updateLightmap(light);
        ByteBuffer vertices = ByteBuffer.allocateDirect(64).order(ByteOrder.nativeOrder());
        float[][] v = {{-.8f, -.8f, 0, 0}, {.8f, -.8f, 1, 0}, {.8f, .8f, 1, 1}, {-.8f, .8f, 0, 1}};
        for (float[] p : v)
            vertices.putShort((short) Math.round((p[0] + 16) * 1024)).putShort((short) Math.round((p[1] + 16) * 1024))
                    .putShort((short) Math.round((.35f + 16) * 1024)).putShort((short) 0xf0f0).putInt(-1)
                    .putShort((short) Math.round(p[2] * 65535)).putShort((short) Math.round(p[3] * 65535));
        vertices.flip();
        ByteBuffer indices = ByteBuffer.allocateDirect(24).order(ByteOrder.nativeOrder());
        for (int i : new int[]{0, 1, 2, 2, 3, 0}) indices.putInt(i);
        indices.flip();
        NativeDx12.updateTerrainSection(1, 0, 0, 0, vertices, 4, indices, new int[]{6, 0, 0});
        NativeDx12.setVisibleSections(new long[]{1}, 1, true);
    }

    /** Renders the terrain into the shared images, which the world pass reads as the scene. */
    private void terrain() {
        float[] matrix = new float[28];
        new Matrix4f().get(matrix);
        matrix[20] = 100;
        matrix[21] = 200;
        for (int i = 24; i < 28; i++) matrix[i] = 1;
        assertEquals(0, NativeDx12.renderInterop(matrix, 0, 0, 0, 256, frame, 0, new float[0], false, true));
        assertTrue(NativeDx12.waitInteropFrame(frame + 1));
        NativeDx12.signalInteropFence(frame + 1);
        frame++;
    }

    private ByteBuffer terrainOnly() {
        terrain();
        return read();
    }

    private ByteBuffer world(float[] u) {
        terrain();
        assertEquals(0, NativeDx12.renderWorldInterop(u, frame));
        assertTrue(NativeDx12.waitInteropFrame(frame + 1));
        ByteBuffer out = read();
        NativeDx12.signalInteropFence(frame + 1);
        frame++;
        return out;
    }

    private ByteBuffer read() {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            var objects = stack.pointers(colorObject, depthObject);
            assertTrue(WGLNVDXInterop.wglDXLockObjectsNV(device, objects));
            ByteBuffer pixels = ByteBuffer.allocateDirect(width * height * 4);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, color);
            GL11.glGetTexImage(GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, pixels);
            assertTrue(WGLNVDXInterop.wglDXUnlockObjectsNV(device, objects));
            GL11.glFinish();
            return pixels;
        }
    }

    private long register(long resource, int texture) {
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, texture);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);
        long result = WGLNVDXInterop.wglDXRegisterObjectNV(device, resource, texture, GL11.GL_TEXTURE_2D, WGLNVDXInterop.WGL_ACCESS_READ_ONLY_NV);
        assertNotEquals(0, result);
        return result;
    }

    private JsonObject manifest() throws Exception {
        return JsonParser.parseString(Files.readString(pack.resolve("raydiance.json"))).getAsJsonObject();
    }

    private static int optionIndex(JsonObject manifest, String key) {
        var options = manifest.getAsJsonArray("shaderOptions");
        for (int i = 0; i < options.size(); i++) if (options.get(i).getAsJsonObject().get("key").getAsString().equals(key)) return i;
        throw new AssertionError("Unknown option " + key);
    }

    /** Same layout as NativeShaderPacks.render: engine 0..23, pack 32..63, frame state 64..146. */
    private float[] uniforms(JsonObject manifest, JsonObject preset, Vector3f sunView, float rain, int eyeInWater, float skyLight) {
        float[] u = new float[252];
        var engine = manifest.getAsJsonObject("options");
        for (int i = 0; i < KEYS.length; i++) u[i] = engine.get(KEYS[i]).getAsFloat();
        var options = manifest.getAsJsonArray("shaderOptions");
        for (int i = 0; i < options.size(); i++) u[32 + i] = options.get(i).getAsJsonObject().get("default").getAsFloat();
        u[142] = 1;
        if (preset != null) {
            for (var e : preset.getAsJsonObject("options").entrySet()) u[Arrays.asList(KEYS).indexOf(e.getKey())] = e.getValue().getAsFloat();
            for (var e : preset.getAsJsonObject("shaderValues").entrySet()) u[32 + optionIndex(manifest, e.getKey())] = e.getValue().getAsFloat();
            u[142] = preset.get("quality").getAsFloat();
            u[143] = preset.get("fxaa").getAsBoolean() ? 1 : 0;
        }
        var projection = new Matrix4f().perspective((float) Math.toRadians(70), (float) width / height, .05f, 512);
        projection.get(u, 64);
        new Matrix4f(projection).invert().get(u, 80);
        new Matrix4f().get(u, 96);
        new Matrix4f().get(u, 112);
        Vector3f sun = new Vector3f(sunView).normalize();
        u[128] = sun.x;
        u[129] = sun.y;
        u[130] = sun.z;
        u[131] = Math.max(0, sun.y);
        u[132] = rain;
        u[133] = 0;
        u[134] = 37.5f;
        u[135] = 6000;
        u[136] = 0;
        u[137] = 70;
        u[138] = 0;
        u[139] = 0;
        u[140] = skyLight;
        u[141] = eyeInWater;
        u[144] = .47f;
        u[145] = .65f;
        u[146] = 1f;
        return u;
    }

    private static String rgb(ByteBuffer pixels, int offset) {
        return Byte.toUnsignedInt(pixels.get(offset)) + "," + Byte.toUnsignedInt(pixels.get(offset + 1)) + "," + Byte.toUnsignedInt(pixels.get(offset + 2));
    }

    private static String expand(Path file, int depth) throws Exception {
        if (depth > 8) throw new AssertionError("Include depth");
        StringBuilder out = new StringBuilder();
        for (String line : Files.readAllLines(file)) {
            Matcher include = INCLUDE.matcher(line);
            out.append(include.matches() ? expand(file.getParent().resolve(include.group(1)), depth + 1) : line).append('\n');
        }
        return out.toString();
    }
}
