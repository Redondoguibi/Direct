package com.redondoguibi.direct;

import static org.junit.jupiter.api.Assertions.*;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.joml.Matrix4f;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.lwjgl.glfw.GLFW;
import org.lwjgl.glfw.GLFWNativeWin32;
import org.lwjgl.system.MemoryUtil;

/**
 * DX12 alone: the world passes read the scene depth in place (row-mirroring variants) instead of an exported copy. The
 * backend and the native-only terrain renderer draw the same scene both ways, and every byte of the result must match.
 * A pass that uses its depth input in any way other than Load must keep the exported copy.
 *
 * <p>{@code DIRECT_TEST_D3D12_DEBUG=1}: also runs the D3D12 debug layer and fails on any message (run this class alone:
 * the layer can only be enabled before the process creates a device). {@code DIRECT_TEST_PACKS=dir;dir}: also runs the
 * world passes of those shader packs (raydiance.json folders).
 */
@Tag("graphics")
@EnabledOnOs(OS.WINDOWS)
class SceneDepthInPlaceTest {
    private static final int GL_RGBA = 6408, GL_RGBA8 = 32856, GL_DEPTH_COMPONENT32F = 36012;
    private static final int COLOR = 1, DEPTH = 2, SCENE = 1, FLOATS = 252;
    private static final boolean DEBUG_LAYER = "1".equals(System.getenv("DIRECT_TEST_D3D12_DEBUG"));
    private static final String HEADER = """
            Texture2D<float4> Previous : register(t0);
            Texture2D<float> Depth : register(t1);
            Texture2D<float4> Original : register(t2);
            Texture2D<float4> Buffer0 : register(t4);
            SamplerState LinearClamp : register(s0);
            SamplerState PointClamp : register(s1);
            cbuffer Frame : register(b0) { float4 DirectFrame; float4 Data[63]; };
            """;
    /** Uses the depth beyond the edges, with derivatives, and next to the color. */
    private static final String LAST = HEADER + """
            float4 main(float4 p : SV_Position) : SV_Target0 {
                int2 at = int2(p.xy);
                float d = Depth.Load(int3(at, 0));
                float right = Depth.Load(int3(at + int2(1, 0), 0));
                float above = Depth.Load(int3(at - int2(0, 1), 0));
                float below = Depth.Load(int3(at + int2(0, 1), 0));
                float4 color = Original.Load(int3(at, 0));
                return float4(frac(d * 97 + ddx(d) * 13), frac(right * 53 + above * 31), frac(below * 71 + ddy(d) * 7), color.r * 0.5 + d * 0.5);
            }
            """;

    private static final Class<?> BACKEND;
    static {
        try {
            BACKEND = Class.forName("com.redondoguibi.direct.backend.Dx12BackendNative");
        } catch (ClassNotFoundException ex) {
            throw new ExceptionInInitializerError(ex);
        }
    }

    private long window;
    private int width, height;
    private long frame;
    private int[] sceneColor;
    private float[] sceneDepth; // per texel, OpenGL rows (bottom-up), as the backend stores it
    private boolean rendererOpen, backendOpen;

    /** Package-private natives of the backend package. */
    private static Object backend(String name, Object... args) {
        for (Method method : BACKEND.getDeclaredMethods()) {
            if (!method.getName().equals(name) || method.getParameterCount() != args.length) continue;
            try {
                method.setAccessible(true);
                return method.invoke(null, args);
            } catch (InvocationTargetException ex) {
                if (ex.getCause() instanceof RuntimeException cause) throw cause;
                throw new AssertionError(ex.getCause());
            } catch (IllegalAccessException ex) {
                throw new AssertionError(ex);
            }
        }
        throw new AssertionError("no " + name + " with " + args.length + " parameters");
    }

    private void open(int w, int h) {
        System.load(Path.of("build/generated/nativeResources/META-INF/native/windows-x86_64/direct_renderer.dll").toAbsolutePath().toString());
        width = w;
        height = h;
        frame = 0;
        assertTrue(GLFW.glfwInit());
        GLFW.glfwDefaultWindowHints();
        GLFW.glfwWindowHint(GLFW.GLFW_VISIBLE, 0);
        GLFW.glfwWindowHint(GLFW.GLFW_CLIENT_API, GLFW.GLFW_NO_API);
        window = GLFW.glfwCreateWindow(w, h, "Scene depth test", 0, 0);
        assertNotEquals(0, window);
        backend("create", DEBUG_LAYER, false);
        backendOpen = true;
        NativeDx12.setOpenGlBridge(false);
        try {
            NativeDx12.initializeInterop(w, h, true, 16, 8, 64);
            rendererOpen = true;
        } finally {
            NativeDx12.setOpenGlBridge(true);
        }
        assertTrue(NativeDx12.interopNativeOnly());
        ByteBuffer atlas = ByteBuffer.allocateDirect(64);
        for (int i = 0; i < 16; i++) atlas.putInt(-1);
        NativeDx12.updateTerrainAtlas(new ByteBuffer[] {atlas.flip()}, 4, 4, false, 1);
        ByteBuffer light = ByteBuffer.allocateDirect(1024);
        for (int i = 0; i < 256; i++) light.putInt(-1);
        NativeDx12.updateLightmap(light.flip());
        float[] matrix = new float[28];
        new Matrix4f().get(matrix);
        assertEquals(0, NativeDx12.renderInterop(matrix, 0, 0, 0, 256, frame, 0, new float[0], false, true));
        long value = ++frame;
        assertTrue(NativeDx12.waitInteropFrame(value));
        NativeDx12.signalInteropFence(value);

        backend("textureImage", COLOR, 0, GL_RGBA8, w, h);
        backend("textureImage", DEPTH, 0, GL_DEPTH_COMPONENT32F, w, h);
        backend("attach", SCENE, 0, COLOR);
        backend("attach", SCENE, 1, DEPTH);
        Random random = new Random(w * 31L + h);
        sceneColor = new int[w * h];
        for (int i = 0; i < sceneColor.length; i++) sceneColor[i] = random.nextInt();
        sceneDepth = new float[w * h];
        // Cells one row high, so a wrong row never matches; about a fifth of them is sky.
        int cell = Math.max(4, w / 16);
        for (int y = 0; y < h; y++)
            for (int x = 0; x < w; x += cell) {
                float depth = random.nextInt(5) == 0 ? 1 : 0.9f + random.nextFloat() * 0.0999f;
                for (int i = x; i < Math.min(w, x + cell); i++) sceneDepth[y * w + i] = depth;
            }
        drawScene();
        present(); // DX12 alone: the renderer stops exporting for OpenGL
    }

    private void present() {
        backend("present", GLFWNativeWin32.glfwGetWin32Window(window), COLOR, width, height, false, false, true);
    }

    @AfterEach
    void close() {
        try {
            if (rendererOpen) NativeDx12.shutdownInterop();
        } finally {
            if (backendOpen) {
                backend("leaveBackendOnly");
                backend("destroy");
            }
            rendererOpen = backendOpen = false;
            if (window != 0) GLFW.glfwDestroyWindow(window);
            window = 0;
            GLFW.glfwTerminate();
        }
    }

    private void drawScene() {
        ByteBuffer pixels = MemoryUtil.memAlloc(width * height * 4).order(ByteOrder.LITTLE_ENDIAN);
        try {
            pixels.asIntBuffer().put(sceneColor);
            backend("textureSubImage", COLOR, 0, 0, 0, width, height, GL_RGBA, MemoryUtil.memAddress(pixels), width, 0, 0, 4);
        } finally {
            MemoryUtil.memFree(pixels);
        }
        for (int y = 0; y < height; y++)
            for (int x = 0; x < width; ) {
                int end = x + 1;
                while (end < width && sceneDepth[y * width + end] == sceneDepth[y * width + x]) end++;
                backend("clear", SCENE, 0x100, 0f, 0f, 0f, 0f, sceneDepth[y * width + x], new int[] {1, x, y, end - x, 1}, 0);
                x = end;
            }
    }

    /** One world frame over a fresh copy of the scene; the resulting scene color, OpenGL rows. */
    private byte[] world(float[] uniforms, boolean intoScene, boolean depthInPlace) {
        drawScene();
        assertEquals(true, backend("exportWorldScene", SCENE, true, intoScene, depthInPlace));
        assertEquals(0, NativeDx12.renderWorldForBackend(uniforms, frame));
        long value = ++frame;
        assertEquals(true, backend("importScene", SCENE, value, false));
        NativeDx12.signalInteropFence(value);
        ByteBuffer out = ByteBuffer.allocateDirect(width * height * 4);
        backend("readback", COLOR, out); // runs everything and waits for it
        if (DEBUG_LAYER) assertNoMessages();
        byte[] image = new byte[out.capacity()];
        out.get(image);
        return image;
    }

    /** A pipeline that is not in the on-disk library yet is only a cache miss; everything else fails. */
    private static void assertNoMessages() {
        StringBuilder rest = new StringBuilder();
        for (String message : ((String) backend("messages")).split("[|]"))
            if (!message.isBlank() && !message.contains("This library does not have a pipeline stored with name"))
                rest.append(message).append(" | ");
        assertEquals("", rest.toString(), "D3D12 debug layer");
    }

    private static long depthReads() { return (Long) backend("sceneDepthReads"); }

    private static int distinctColors(byte[] image) {
        var colors = new java.util.HashSet<Integer>();
        for (ByteBuffer pixels = ByteBuffer.wrap(image); pixels.hasRemaining(); ) colors.add(pixels.getInt());
        return colors.size();
    }

    /** Both ways, with and without the last pass drawing into the scene. Alternates twice, so neither way leaves state behind. */
    private void assertSame(String what, String[] sources, float[] uniforms, boolean expectInPlace) {
        NativeDx12.configureWorldPasses(sources);
        for (boolean intoScene : new boolean[] {true, false}) {
            String label = what + " " + width + "x" + height + (intoScene ? " into the scene" : " imported");
            byte[] exported = world(uniforms, intoScene, false);
            assertTrue(distinctColors(exported) > 8, label + ": the passes drew something");
            for (int round = 0; round < 2; round++) {
                long before = depthReads();
                byte[] inPlace = world(uniforms, intoScene, true);
                String status = NativeDx12.worldSceneStatus();
                assertEquals(expectInPlace ? 1 : 0, depthReads() - before, label + ": " + status);
                assertTrue(status.contains(expectInPlace ? "scene depth read in place" : "scene depth exported ("), label + ": " + status);
                assertArrayEquals(exported, inPlace, label + ": " + status);
                assertArrayEquals(exported, world(uniforms, intoScene, false), label + ": exported again");
            }
        }
    }

    private static float[] noUniforms(int passes) { return new float[passes * FLOATS]; }

    @Test
    void readsTheDepthOfTheMirroredRow() {
        for (int h : new int[] {37, 36}) {
            open(64, h);
            NativeDx12.configureWorldPasses(new String[] {HEADER
                    + "float4 main(float4 p : SV_Position) : SV_Target0 { uint bits = asuint(Depth.Load(int3(int2(p.xy), 0)));"
                    + " return float4(bits & 255, (bits >> 8) & 255, (bits >> 16) & 255, bits >> 24) / 255.0; }"});
            for (boolean intoScene : new boolean[] {true, false}) {
                long before = depthReads();
                ByteBuffer image = ByteBuffer.wrap(world(noUniforms(1), intoScene, true)).order(ByteOrder.LITTLE_ENDIAN);
                assertEquals(1, depthReads() - before, NativeDx12.worldSceneStatus());
                // The exact bits of the known scene, not only agreement between the two paths.
                for (int i = 0; i < sceneDepth.length; i++)
                    assertEquals(Float.floatToRawIntBits(sceneDepth[i]), image.getInt(i * 4), "row " + i / 64 + " column " + i % 64);
            }
            close();
        }
    }

    @Test
    void matchesTheExportedCopy() {
        String buffer = "// direct:buffer 0 rgba16f\n";
        String computeDepth = buffer + "// direct:compute\n// direct:outputs 0\n" + HEADER
                + "RWTexture2D<float4> Out0 : register(u0);"
                + "[numthreads(8, 8, 1)] void main(uint3 id : SV_DispatchThreadID) {"
                + " Out0[id.xy] = float4(Depth.Load(int3(id.xy, 0)), Original.Load(int3(id.xy, 0)).gb, 1); }";
        String addBuffer = buffer + LAST.replace("float4 color = Original.Load(int3(at, 0));", "float4 color = Buffer0.Load(int3(at, 0));");
        String hdr = "// direct:target=rgba16f\n" + HEADER
                + "float4 main(float4 p : SV_Position) : SV_Target0 { return float4(Depth.Load(int3(int2(p.xy), 0)) * 4, Previous.Load(int3(int2(p.xy), 0)).rgb); }";
        String afterHdr = LAST.replace("Original.Load(int3(at, 0))", "Previous.Load(int3(at, 0))");
        String depthOnlyFirst = HEADER
                + "float4 main(float4 p : SV_Position) : SV_Target0 { return Previous.Load(int3(int2(p.xy), 0)).bgra; }";
        String customVertex = "// direct:fullscreen-vertex\n" + HEADER + """
                #ifdef DIRECT_FULLSCREEN_VERTEX
                struct V { float4 position : SV_Position; float tint : TEXCOORD0; };
                V passVertex(uint id : SV_VertexID) {
                    float2 corner = float2((id << 1) & 2, id & 2);
                    V v;
                    v.position = float4(corner * float2(2, -2) + float2(-1, 1), 0, 1);
                    v.tint = Depth.Load(int3(3, 5, 0));
                    return v;
                }
                float4 main(V v) : SV_Target0 {
                    float d = Depth.Load(int3(int2(v.position.xy), 0));
                    return float4(frac(d * 97 + ddy(d) * 7), frac(v.tint * 211), frac(d * 13), 1);
                }
                #endif
                """;
        for (int h : new int[] {37, 36}) {
            open(64, h);
            assertSame("one pass", new String[] {LAST}, noUniforms(1), true);
            assertSame("compute", new String[] {computeDepth, addBuffer}, noUniforms(2), true);
            assertSame("hdr", new String[] {hdr, afterHdr}, noUniforms(2), true);
            assertSame("first pass without depth", new String[] {depthOnlyFirst, LAST}, noUniforms(2), true);
            assertSame("last pass without depth", new String[] {hdr, depthOnlyFirst}, noUniforms(2), true);
            assertSame("custom vertex shader", new String[] {customVertex}, noUniforms(1), true);
            // Declaration spellings, and a commented-out declaration that must stay a comment.
            assertSame("spelling", new String[] {"// Texture2D<float> Old : register(t1);\n" + LAST.replace(
                    "Texture2D<float> Depth : register(t1);", "Texture2D <float>  Depth:register( t1 , space0 ) ;")}, noUniforms(1), true);
            close();
        }
    }

    @Test
    void otherDepthReadsKeepTheExportedCopy() {
        String read = "Depth.Load(int3(at, 0))";
        open(64, 37);
        assertSame("SampleLevel", new String[] {LAST.replace("float d = " + read,
                "float d = Depth.SampleLevel(PointClamp, p.xy / DirectFrame.yz, 0)")}, noUniforms(1), false);
        assertSame("operator[]", new String[] {LAST.replace("float d = " + read, "float d = Depth[at]")}, noUniforms(1), false);
        assertSame("function argument", new String[] {LAST.replace("float4 main(",
                "float read(Texture2D<float> t, int2 at) { return t.Load(int3(at, 0)); }\nfloat4 main(")
                .replace("float d = " + read, "float d = read(Depth, at)")}, noUniforms(1), false);
        assertSame("GetDimensions", new String[] {LAST.replace("float d = " + read,
                "uint w, h; Depth.GetDimensions(w, h); float d = Depth.Load(int3(min(at, int2(w, h) - 1), 0))")}, noUniforms(1), false);
        assertSame("texture array over t1", new String[] {LAST.replace("Texture2D<float4> Previous : register(t0);", "")
                .replace("Texture2D<float> Depth : register(t1);", "Texture2D<float4> Inputs[2] : register(t0);")
                .replace("Depth.Load(int3(at, 0))", "Inputs[1].Load(int3(at, 0)).x")
                .replace("Depth.Load", "Inputs[1].Load").replace("0));\n    float4 color", "0)).x;\n    float4 color")
                .replace("int2(1, 0), 0));", "int2(1, 0), 0)).x;").replace("int2(0, 1), 0));", "int2(0, 1), 0)).x;")}, noUniforms(1), false);
        assertSame("reserved name", new String[] {"// DirectSceneDepth\n" + LAST}, noUniforms(1), false);
        // One pass that cannot keeps the whole graph on the copy.
        assertSame("one of two passes", new String[] {LAST, LAST.replace("float d = " + read, "float d = Depth[at]")}, noUniforms(2), false);
    }

    @Test
    void realPacksMatchTheExportedCopy() throws Exception {
        String packs = System.getenv("DIRECT_TEST_PACKS");
        Assumptions.assumeTrue(packs != null && !packs.isBlank(), "DIRECT_TEST_PACKS is not set");
        for (int h : new int[] {181, 180}) {
            open(320, h);
            for (String directory : packs.split(";")) {
                Path pack = Path.of(directory);
                JsonObject manifest = JsonParser.parseString(Files.readString(pack.resolve("raydiance.json"))).getAsJsonObject();
                float[] options = new float[32];
                StringBuilder names = new StringBuilder();
                int option = 0;
                for (var element : manifest.getAsJsonArray("shaderOptions")) {
                    JsonObject json = element.getAsJsonObject();
                    options[option] = json.get("default").getAsFloat();
                    names.append("#define ").append(json.get("uniform").getAsString()).append(" (RaydianceData[")
                            .append(8 + option / 4).append("][").append(option % 4).append("])\n");
                    option++;
                }
                List<String> sources = new ArrayList<>();
                for (var element : manifest.getAsJsonArray("worldPasses")) {
                    JsonObject json = element.isJsonObject() ? element.getAsJsonObject() : null;
                    String file = json == null ? element.getAsString() : json.get("file").getAsString();
                    String target = json != null && json.has("target") ? "// direct:target=" + json.get("target").getAsString() + "\n" : "";
                    sources.add(target + names + include(pack, pack.resolve(file)));
                }
                float[] all = new float[FLOATS * sources.size()];
                for (int p = 0; p < sources.size(); p++) System.arraycopy(frameUniforms(options), 0, all, p * FLOATS, FLOATS);
                assertSame(pack.getFileName().toString(), sources.toArray(String[]::new), all, true);
                System.out.println("real pack " + pack.getFileName() + " " + width + "x" + height + ": " + sources.size()
                        + " passes identical; " + NativeDx12.worldSceneStatus());
            }
            close();
        }
    }

    private static String include(Path root, Path file) throws java.io.IOException {
        StringBuilder out = new StringBuilder();
        for (String line : Files.readAllLines(file)) {
            var match = java.util.regex.Pattern.compile("\\s*#include\\s+\"([^\"]+)\".*").matcher(line);
            out.append(match.matches() ? include(root, root.resolve(match.group(1))) : line).append('\n');
        }
        return out.toString();
    }

    /** Minecraft-like frame block, as LusPassBench.uniforms builds it: a day scene with the sun up. */
    private float[] frameUniforms(float[] options) {
        float[] data = new float[FLOATS];
        System.arraycopy(options, 0, data, 32, options.length); // RaydianceData[8..15]
        Matrix4f projection = new Matrix4f().setPerspective((float) Math.toRadians(70), width / (float) height, 0.05f, 768f);
        Matrix4f view = new Matrix4f().rotateX((float) Math.toRadians(8)).rotateY((float) Math.toRadians(30));
        projection.get(data, 64);
        new Matrix4f(projection).invert().get(data, 80);
        new Matrix4f(view).invert().get(data, 96);
        view.get(data, 112);
        var sun = view.transformDirection(new org.joml.Vector3f(0.35f, 0.85f, 0.25f).normalize());
        float[] world = {sun.x, sun.y, sun.z, 0.9f, 0, 0, 123.4f, 4000, 10.5f, 72, -3.25f, 0, 1, 0, 0, 0, 0.47f, 0.65f, 1, 1};
        System.arraycopy(world, 0, data, 128, world.length);
        return data;
    }
}
