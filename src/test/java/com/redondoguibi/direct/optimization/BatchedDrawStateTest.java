package com.redondoguibi.direct.optimization;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.FloatBuffer;
import java.nio.IntBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import org.junit.jupiter.api.Test;

/**
 * {@link BatchedDrawState} against a small model of the GL calls vanilla makes per draw ({@code setFilter},
 * {@code apply}, draw, {@code clear}) and of the state the driver keeps (bound program, uniform values per program,
 * texture per unit, filters per texture). The mixins' logic is repeated here on plain objects: every draw must see
 * the state vanilla gives it, and the state after the window must be vanilla's, with fewer calls.
 */
class BatchedDrawStateTest {
    /** The driver: what each draw sees. */
    static final class Gl {
        int program, activeUnit, calls;
        final int[] unitTexture = new int[4];
        final Map<Long, String> uniforms = new HashMap<>();
        final Map<Integer, String> filters = new HashMap<>();
        final List<String> draws = new ArrayList<>();

        void useProgram(int id) { program = id; calls++; }

        void uniform(int location, String values) {
            calls++;
            if (program != 0 && location >= 0) uniforms.put((long) program << 32 | location, values);
        }

        void bindTexture(int id) {
            if (unitTexture[activeUnit] != id) {
                unitTexture[activeUnit] = id;
                calls++;
            }
        }

        void texParameter(int texture, String value) {
            filters.put(texture, value);
            calls++;
        }

        void draw(Shader shader) {
            StringBuilder seen = new StringBuilder("program " + program);
            for (Uniform u : shader.uniforms) seen.append(' ').append(uniforms.get((long) program << 32 | u.location));
            for (int unit = 0; unit < shader.samplers; unit++) {
                seen.append(" unit").append(unit).append('=').append(unitTexture[unit]).append(' ')
                        .append(uniforms.get((long) program << 32 | (100 + unit))).append(' ')
                        .append(filters.get(unitTexture[unit]));
            }
            draws.add(seen.toString());
            calls++;
        }

        String end() { return program + " " + Arrays.toString(unitTexture) + " " + activeUnit; }
    }

    /** Vanilla's Uniform with the mixin's memory. */
    static final class Uniform implements BatchedDrawState.SentUniform {
        final Gl gl;
        final int location, count;
        final FloatBuffer values;
        int window, sentLocation;
        int[] sent;

        Uniform(Gl gl, int location, int count) {
            this.gl = gl;
            this.location = location;
            this.count = count;
            this.values = FloatBuffer.allocate(count);
        }

        void upload() {
            window = 0; // the mixin's HEAD inject
            float[] copy = new float[count];
            values.get(0, copy);
            gl.uniform(location, Arrays.toString(copy));
        }

        @Override
        public boolean direct$sentInWindow(int current) {
            return current != 0 && window == current && sentLocation == location
                    && BatchedDrawState.sameValues(null, values, count, sent);
        }

        @Override
        public void direct$markSent(int current) {
            sent = BatchedDrawState.copyValues(null, values, count, sent);
            sentLocation = location;
            window = current;
        }
    }

    /** Vanilla's ShaderInstance apply/clear with the mixin's wraps. */
    static final class Shader implements BatchedDrawState.HeldShader {
        static int lastProgram = -1;
        final Gl gl;
        final int program, samplers;
        final List<Uniform> uniforms = new ArrayList<>();
        final int[] samplerTexture;
        int[] units;

        Shader(Gl gl, int program, int samplers, int uniformCount) {
            this.gl = gl;
            this.program = program;
            this.samplers = samplers;
            this.samplerTexture = new int[samplers];
            for (int i = 0; i < uniformCount; i++) uniforms.add(new Uniform(gl, i, 1 + i % 4));
        }

        void apply() {
            if (program != lastProgram) {
                gl.useProgram(program);
                lastProgram = program;
            }
            int previous = gl.activeUnit;
            for (int j = 0; j < samplers; j++) {
                // Uniform.uploadInteger(location, j), wrapped
                boolean skip = false;
                if (BatchedDrawState.window() != 0) {
                    if (units == null) units = new int[1 + 2 * samplers];
                    skip = BatchedDrawState.unitSent(units, 100 + j, j);
                }
                if (!skip) gl.uniform(100 + j, "unit " + j);
                gl.activeUnit = j;
                gl.bindTexture(samplerTexture[j]);
            }
            gl.activeUnit = previous;
            for (Uniform u : uniforms) {
                if (!BatchedDrawState.uploadNeeded(u)) continue;
                u.upload();
                BatchedDrawState.uploaded(u);
            }
        }

        void clear() {
            if (BatchedDrawState.holdClear(this)) return;
            gl.useProgram(0);
            lastProgram = -1;
            int previous = gl.activeUnit;
            for (int j = 0; j < samplers; j++) {
                gl.activeUnit = j;
                gl.bindTexture(0);
            }
            gl.activeUnit = previous;
        }

        @Override
        public void direct$clearNow() { clear(); }
    }

    /** Vanilla's AbstractTexture.setFilter with the mixin's check. */
    static final class Texture {
        final Gl gl;
        final int id;
        int window;
        boolean blur, mipmap;

        Texture(Gl gl, int id) {
            this.gl = gl;
            this.id = id;
        }

        void setFilter(boolean b, boolean m) {
            int current = BatchedDrawState.window();
            if (current != 0 && window == current && blur == b && mipmap == m) {
                gl.bindTexture(id);
                BatchedDrawState.filterSkipped();
                return;
            }
            if (current != 0) {
                window = current;
                blur = b;
                mipmap = m;
            }
            gl.bindTexture(id);
            gl.texParameter(id, (b ? "linear" : "nearest") + (m ? "+mip" : ""));
        }
    }

    record Draw(int shader, int texture, boolean blur, boolean mipmap, int changedUniform, float value) {}

    static List<Draw> scene(Random random, int draws, int shaders, int textures) {
        List<Draw> list = new ArrayList<>();
        for (int i = 0; i < draws; i++) {
            int changed = random.nextInt(6) == 0 ? random.nextInt(5) : -1;
            list.add(new Draw(random.nextInt(shaders), 1 + random.nextInt(textures), random.nextInt(8) == 0,
                    random.nextInt(8) == 0, changed, random.nextInt(3)));
        }
        return list;
    }

    /** Runs a frame: some vanilla draws, a window of batched draws, more vanilla draws. Returns what every draw saw. */
    static Gl run(List<Draw> before, List<Draw> window, List<Draw> after, boolean batched) {
        Gl gl = new Gl();
        Shader.lastProgram = -1;
        List<Shader> shaders = new ArrayList<>();
        for (int s = 0; s < 4; s++) shaders.add(new Shader(gl, 10 + s, 1 + s % 3, 5));
        List<Texture> textures = new ArrayList<>();
        for (int t = 0; t <= 8; t++) textures.add(new Texture(gl, t));
        for (int pass = 0; pass < 3; pass++) {
            List<Draw> draws = pass == 0 ? before : pass == 1 ? window : after;
            if (pass == 1 && batched) BatchedDrawState.begin();
            for (Draw d : draws) {
                Shader shader = shaders.get(d.shader() % shaders.size());
                Texture texture = textures.get(d.texture());
                texture.setFilter(d.blur(), d.mipmap()); // RenderType.setupRenderState: the texture shard
                shader.samplerTexture[0] = d.texture();
                for (int j = 1; j < shader.samplers; j++) shader.samplerTexture[j] = 7 + j % 2; // overlay, lightmap
                if (d.changedUniform() >= 0) shader.uniforms.get(d.changedUniform()).values.put(0, d.value());
                shader.apply();
                if (d.changedUniform() == 4 && pass != 1) {
                    // Outside the window, like a chunk offset: set and sent after apply(), while the program is bound.
                    shader.uniforms.get(4).values.put(0, d.value() + 10f);
                    shader.uniforms.get(4).upload();
                }
                gl.draw(shader);
                shader.clear();
            }
            if (pass == 1 && batched) BatchedDrawState.end();
        }
        return gl;
    }

    @Test
    void everyDrawSeesVanillasStateWithFewerCalls() {
        Random random = new Random(42);
        long vanillaCalls = 0, batchedCalls = 0;
        for (int round = 0; round < 400; round++) {
            List<Draw> before = scene(random, 1 + random.nextInt(6), 4, 6);
            List<Draw> window = scene(random, 1 + random.nextInt(60), 1 + random.nextInt(4), 1 + random.nextInt(6));
            List<Draw> after = scene(random, random.nextInt(6), 4, 6);
            Gl vanilla = run(before, window, after, false);
            Gl batched = run(before, window, after, true);
            assertEquals(vanilla.draws, batched.draws, "round " + round);
            assertEquals(vanilla.end(), batched.end(), "state after the frame, round " + round);
            assertEquals(vanilla.filters, batched.filters, "texture filters, round " + round);
            assertEquals(vanilla.uniforms, batched.uniforms, "uniform values, round " + round);
            vanillaCalls += vanilla.calls;
            batchedCalls += batched.calls;
        }
        assertTrue(batchedCalls < vanillaCalls * 0.5, batchedCalls + " calls against " + vanillaCalls);
    }

    /**
     * Two windows with vanilla draws between them and GL changed behind the mod's back before and after those: the
     * vanilla draws and the second window must send everything again.
     */
    static Gl twoWindows(List<Draw> first, List<Draw> between, List<Draw> second, boolean batched) {
        Gl gl = new Gl();
        Shader.lastProgram = -1;
        List<Shader> shaders = new ArrayList<>();
        for (int s = 0; s < 4; s++) shaders.add(new Shader(gl, 10 + s, 1 + s % 3, 5));
        List<Texture> textures = new ArrayList<>();
        for (int t = 0; t <= 8; t++) textures.add(new Texture(gl, t));
        for (int pass = 0; pass < 3; pass++) {
            if (batched && pass != 1) BatchedDrawState.begin();
            for (Draw d : pass == 0 ? first : pass == 1 ? between : second) {
                Shader shader = shaders.get(d.shader() % shaders.size());
                textures.get(d.texture()).setFilter(d.blur(), d.mipmap());
                shader.samplerTexture[0] = d.texture();
                for (int j = 1; j < shader.samplers; j++) shader.samplerTexture[j] = 7 + j % 2;
                if (d.changedUniform() >= 0) shader.uniforms.get(d.changedUniform()).values.put(0, d.value());
                shader.apply();
                gl.draw(shader);
                shader.clear();
            }
            if (batched && pass != 1) BatchedDrawState.end();
            if (pass < 2) {
                // Someone else's GL calls: a texture re-uploaded with other filters, uniforms set directly.
                for (int t = 1; t <= 6; t++) gl.texParameter(t, "foreign");
                for (Shader shader : shaders) {
                    gl.useProgram(shader.program);
                    gl.uniform(0, "foreign");
                    gl.uniform(100, "foreign unit");
                }
                gl.useProgram(0);
            }
        }
        return gl;
    }

    @Test
    void aSecondWindowSendsEverythingAgain() {
        Random random = new Random(7);
        for (int round = 0; round < 200; round++) {
            List<Draw> first = scene(random, 1 + random.nextInt(30), 1 + random.nextInt(4), 1 + random.nextInt(6));
            List<Draw> between = scene(random, random.nextInt(8), 4, 6);
            List<Draw> second = scene(random, 1 + random.nextInt(30), 1 + random.nextInt(4), 1 + random.nextInt(6));
            Gl vanilla = twoWindows(first, between, second, false), batched = twoWindows(first, between, second, true);
            assertEquals(vanilla.draws, batched.draws, "round " + round);
            assertEquals(vanilla.end(), batched.end(), "round " + round);
        }
    }

    @Test
    void nothingIsKeptOutsideAWindow() {
        assertEquals(0, BatchedDrawState.window());
        Gl gl = new Gl();
        Shader shader = new Shader(gl, 5, 2, 3);
        assertFalse(BatchedDrawState.holdClear(shader));
        Uniform uniform = shader.uniforms.get(0);
        uniform.direct$markSent(BatchedDrawState.window());
        assertTrue(BatchedDrawState.uploadNeeded(uniform));
        assertFalse(BatchedDrawState.unitSent(new int[5], 3, 0));
    }

    @Test
    void anUploadOutsideApplyIsSentAgainInTheWindow() {
        Gl gl = new Gl();
        Shader shader = new Shader(gl, 5, 1, 2);
        Uniform uniform = shader.uniforms.get(1);
        BatchedDrawState.begin();
        try {
            assertTrue(BatchedDrawState.uploadNeeded(uniform));
            uniform.upload();
            BatchedDrawState.uploaded(uniform);
            assertFalse(BatchedDrawState.uploadNeeded(uniform));
            uniform.upload(); // e.g. a chunk offset: the value the program holds is no longer known
            assertTrue(BatchedDrawState.uploadNeeded(uniform));
            BatchedDrawState.uploaded(uniform);
            uniform.values.put(0, 3f);
            assertTrue(BatchedDrawState.uploadNeeded(uniform), "a new value is sent");
        } finally {
            BatchedDrawState.end();
        }
        BatchedDrawState.begin();
        try {
            assertTrue(BatchedDrawState.uploadNeeded(uniform), "every window starts by sending everything");
        } finally {
            BatchedDrawState.end();
        }
    }

    @Test
    void heldClearsRunOnceEachWhenTheWindowEnds() {
        Gl gl = new Gl();
        Shader a = new Shader(gl, 1, 3, 1), b = new Shader(gl, 2, 1, 1);
        BatchedDrawState.begin();
        assertTrue(BatchedDrawState.holdClear(a));
        assertTrue(BatchedDrawState.holdClear(b));
        assertTrue(BatchedDrawState.holdClear(a));
        int before = gl.calls;
        BatchedDrawState.end();
        assertEquals(2, gl.calls - before, "one glUseProgram(0) per held shader, nothing was bound");
        assertFalse(BatchedDrawState.holdClear(a), "outside the window clear runs at once");
        // More shaders than can wait: the extra ones clear at once.
        BatchedDrawState.begin();
        try {
            for (int i = 0; i < BatchedDrawState.MAX_HELD; i++) assertTrue(BatchedDrawState.holdClear(new Shader(gl, 20 + i, 1, 1)));
            assertFalse(BatchedDrawState.holdClear(new Shader(gl, 99, 1, 1)));
        } finally {
            BatchedDrawState.end();
        }
    }

    @Test
    void valuesCompareBitForBit() {
        FloatBuffer floats = FloatBuffer.wrap(new float[] {1f, 0f, Float.NaN});
        int[] bits = BatchedDrawState.copyValues(null, floats, 3, null);
        assertTrue(BatchedDrawState.sameValues(null, floats, 3, bits));
        floats.put(1, -0f);
        assertFalse(BatchedDrawState.sameValues(null, floats, 3, bits), "-0 is not +0");
        IntBuffer ints = IntBuffer.wrap(new int[] {4, 5});
        bits = BatchedDrawState.copyValues(ints, null, 2, bits);
        assertTrue(BatchedDrawState.sameValues(ints, null, 2, bits));
        ints.put(0, 6);
        assertFalse(BatchedDrawState.sameValues(ints, null, 2, bits));
        assertFalse(BatchedDrawState.sameValues(ints, null, 2, null));
    }
}
