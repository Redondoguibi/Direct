package com.redondoguibi.direct.optimization;

import java.nio.FloatBuffer;
import java.nio.IntBuffer;

/**
 * GL state kept between the draws of one batched window (feature {@code iris.batched_entities}).
 *
 * <p>Vanilla ends every {@code RenderType.draw} with {@code ShaderInstance.clear}, which binds program 0 and unbinds
 * the shader's textures, and starts the next one by binding them again: the program, each sampler's texture and unit,
 * every uniform ({@code Uniform.upload} ignores its dirty flag, so all of them go to the driver on every draw) and the
 * texture's filter ({@code AbstractTexture.setFilter} sets both filters on every draw). The batched draws of a window
 * come one after another with nothing else in between, and in a window drawn in layers (name tags) the same programs
 * and textures come back in every layer. Inside the window:
 * <ul>
 * <li>the shaders' {@code clear} waits until the window ends (then each shader used is cleared once), so a draw that
 * uses the same program as the one before binds nothing, and textures already on their unit stay there;</li>
 * <li>a uniform is sent only when its value differs from the one this window last sent to its program;</li>
 * <li>a sampler's unit number is sent once per program;</li>
 * <li>a texture's filters are set once per texture (the texture is still bound, as vanilla binds it).</li>
 * </ul>
 * GL keeps uniform values per program and texture parameters per texture, and nothing but these draws runs until the
 * window ends, so the driver ends in the state vanilla leaves it in: only repeated calls are skipped. Anything sent
 * outside {@code ShaderInstance.apply} forgets what this window sent, so the next window sends everything again.
 * {@code -Ddirect.batchingKeepState=false} goes back to vanilla's calls. Render thread only; no Minecraft classes.
 */
public final class BatchedDrawState {
    static final boolean ENABLED = !"false".equalsIgnoreCase(System.getProperty("direct.batchingKeepState"));
    /** Shaders whose {@code clear} waits for the end of the window; more than this many are cleared at once. */
    static final int MAX_HELD = 16;

    /** A shader whose {@code clear} was postponed. */
    public interface HeldShader {
        /** Runs vanilla's {@code clear} (called once the window is no longer active). */
        void direct$clearNow();
    }

    /** A uniform that remembers the value it last sent inside a window. */
    public interface SentUniform {
        /** Whether its current value is the one sent to the same location in this window. */
        boolean direct$sentInWindow(int window);

        /** Records its current value as sent in this window. */
        void direct$markSent(int window);
    }

    private static boolean active;
    private static int window;
    private static final HeldShader[] held = new HeldShader[MAX_HELD];
    private static int heldCount;
    /** Diagnostics, read and reset by the batching report. */
    static long uniformsSent, uniformsSkipped, unitsSkipped, clearsHeld, filtersSkipped;

    private BatchedDrawState() {}

    /** The batched draws start. */
    static void begin() {
        if (!ENABLED || active) return;
        active = true;
        if (++window == 0) window = 1;
    }

    /** The batched draws ended (also after a failure): every postponed clear runs now. */
    static void end() {
        if (!active) return;
        active = false;
        RuntimeException failure = null;
        for (int i = 0; i < heldCount; i++) {
            HeldShader shader = held[i];
            held[i] = null;
            try {
                shader.direct$clearNow();
            } catch (RuntimeException exception) {
                if (failure == null) failure = exception;
            }
        }
        heldCount = 0;
        if (failure != null) throw failure;
    }

    /** The current window, or 0 outside one. */
    public static int window() { return active ? window : 0; }

    /** From {@code ShaderInstance.clear}: true when the clear waits for the end of the window. */
    public static boolean holdClear(HeldShader shader) {
        if (!active) return false;
        for (int i = 0; i < heldCount; i++) {
            if (held[i] == shader) {
                clearsHeld++;
                return true;
            }
        }
        if (heldCount == MAX_HELD) return false;
        held[heldCount++] = shader;
        clearsHeld++;
        return true;
    }

    /** From {@code ShaderInstance.apply}, before each uniform's upload: false when the program already has this value. */
    public static boolean uploadNeeded(SentUniform uniform) {
        if (!active) return true;
        if (uniform.direct$sentInWindow(window)) {
            uniformsSkipped++;
            return false;
        }
        uniformsSent++;
        return true;
    }

    /** From {@code ShaderInstance.apply}, after a uniform's upload. */
    public static void uploaded(SentUniform uniform) {
        if (active) uniform.direct$markSent(window);
    }

    /** Counts a sampler unit number not sent again. */
    public static void unitSkipped() { unitsSkipped++; }

    /** Counts a texture filter not set again. */
    public static void filterSkipped() { filtersSkipped++; }

    /** Whether the {@code count} values in the uniform's buffer (ints, or floats compared bit for bit) equal {@code bits}. */
    public static boolean sameValues(IntBuffer ints, FloatBuffer floats, int count, int[] bits) {
        if (bits == null || bits.length < count) return false;
        if (ints != null) {
            if (ints.capacity() < count) return false;
            for (int i = 0; i < count; i++) if (ints.get(i) != bits[i]) return false;
            return true;
        }
        if (floats == null || floats.capacity() < count) return false;
        for (int i = 0; i < count; i++) if (Float.floatToRawIntBits(floats.get(i)) != bits[i]) return false;
        return true;
    }

    /** Copies the uniform's values into {@code bits} (allocated when missing or too small) and returns it. */
    public static int[] copyValues(IntBuffer ints, FloatBuffer floats, int count, int[] bits) {
        if (bits == null || bits.length < count) bits = new int[count];
        if (ints != null) {
            for (int i = 0; i < count && i < ints.capacity(); i++) bits[i] = ints.get(i);
        } else if (floats != null) {
            for (int i = 0; i < count && i < floats.capacity(); i++) bits[i] = Float.floatToRawIntBits(floats.get(i));
        }
        return bits;
    }

    /**
     * Sampler units sent in a window, per shader: {@code sent} holds (window, then location/value pairs); returns true
     * when this pair was already sent in the current window, recording it otherwise. {@code sent} needs
     * {@code 1 + 2 * samplers} entries; when it is full the pair is simply sent again.
     */
    public static boolean unitSent(int[] sent, int location, int value) {
        if (!active || sent == null || sent.length < 3) return false;
        if (sent[0] != window) {
            sent[0] = window;
            for (int i = 1; i < sent.length; i++) sent[i] = Integer.MIN_VALUE;
        }
        for (int i = 1; i + 1 < sent.length; i += 2) {
            if (sent[i] == location && sent[i + 1] == value) {
                unitsSkipped++;
                return true;
            }
            if (sent[i] == Integer.MIN_VALUE) {
                sent[i] = location;
                sent[i + 1] = value;
                return false;
            }
        }
        return false;
    }
}
