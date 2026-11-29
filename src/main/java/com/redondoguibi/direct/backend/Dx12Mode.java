package com.redondoguibi.direct.backend;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Properties;
import java.util.function.Predicate;

/**
 * Whether Direct renders the whole frame in DX12 (the backend of docs/arquitetura-dx12-total.md) instead of the hybrid
 * OpenGL/DX12 mode. The choice is made before any mixin is applied, so it lives in
 * {@code config/direct-backend.properties} and takes effect on the next start. It is the default: only
 * {@code dx12.only=false} (written by the panel, or after the DXGI presentation failed) selects the hybrid mode. {@code -Ddirect.phase1.shadow=true},
 * {@code present} and {@code skipGl} still force it for the test harness. No Minecraft classes are referenced.
 */
public final class Dx12Mode {
    public static final String FILE_NAME = "direct-backend.properties";
    public static final String KEY = "dx12.only";
    /** Mods that draw outside blaze3d or replace its draw path: the backend cannot mirror what it never sees. */
    public static final List<String> INCOMPATIBLE = List.of("vulkanmod", "immediatelyfast", "sodium",
            "embeddium", "rubidium", "iris", "oculus", "optifine");

    private Dx12Mode() {}

    /** Pure decision: the file's value, the harness flags and the installed mods (Flywheel assumed hookable). */
    public static Decision resolve(Properties file, boolean flagged, Predicate<String> modLoaded) {
        return resolve(file, flagged, modLoaded, null);
    }

    /**
     * @param flywheelUnsupported {@code null} when Flywheel is absent or its backend switch can be hooked; otherwise
     *     the conflict to report (Flywheel would keep drawing its instances through its own OpenGL pipeline, which the
     *     DX12 backend never sees, so Create's machines would vanish from the frame)
     */
    public static Decision resolve(Properties file, boolean flagged, Predicate<String> modLoaded, String flywheelUnsupported) {
        boolean requested = flagged || Boolean.parseBoolean(file.getProperty(KEY, "true").trim());
        if (!requested) return new Decision(false, false, null);
        String conflict = INCOMPATIBLE.stream().filter(modLoaded).findFirst().orElse(null);
        if (conflict == null && modLoaded.test("flywheel")) conflict = flywheelUnsupported;
        return new Decision(true, conflict == null, conflict);
    }

    /** Class and method FlywheelShaderPackMixin hooks (Flywheel 1.0.x: only its backend checks call it). */
    static final String FLYWHEEL_HOOK_CLASS = "dev/engine_room/flywheel/lib/util/ShadersModHelper.class";
    static final String FLYWHEEL_HOOK_METHOD = "isShaderPackInUse";

    /**
     * Whether the class bytes declare {@code static boolean name()}: the contract the Flywheel mixin relies on. Reads the
     * class file's method table directly (JVMS 4.1), so it does not depend on the ASM version accepting the class version.
     */
    static boolean declaresStaticBooleanMethod(byte[] classBytes, String name) {
        try (var in = new java.io.DataInputStream(new java.io.ByteArrayInputStream(classBytes))) {
            if (in.readInt() != 0xCAFEBABE) return false;
            in.readUnsignedShort(); // minor
            in.readUnsignedShort(); // major
            int count = in.readUnsignedShort();
            String[] utf8 = new String[count];
            for (int i = 1; i < count; i++) {
                int tag = in.readUnsignedByte();
                switch (tag) {
                    case 1 -> utf8[i] = in.readUTF();
                    case 7, 8, 16, 19, 20 -> in.skipNBytes(2);
                    case 15 -> in.skipNBytes(3);
                    case 3, 4, 9, 10, 11, 12, 17, 18 -> in.skipNBytes(4);
                    case 5, 6 -> { in.skipNBytes(8); i++; }
                    default -> { return false; }
                }
            }
            in.skipNBytes(6); // access, this, super
            in.skipNBytes(2L * in.readUnsignedShort()); // interfaces
            for (int table = 0; table < 2; table++) { // fields, then methods
                int members = in.readUnsignedShort();
                for (int m = 0; m < members; m++) {
                    int access = in.readUnsignedShort();
                    String member = utf8[in.readUnsignedShort()];
                    String descriptor = utf8[in.readUnsignedShort()];
                    if (table == 1 && (access & 0x0008) != 0 && name.equals(member) && "()Z".equals(descriptor)) return true;
                    for (int attributes = in.readUnsignedShort(); attributes > 0; attributes--) {
                        in.skipNBytes(2);
                        in.skipNBytes(Integer.toUnsignedLong(in.readInt()));
                    }
                }
            }
            return false;
        } catch (IOException | RuntimeException malformed) {
            return false;
        }
    }

    /** {@code null} when Flywheel is absent or hookable, else e.g. {@code "flywheel 0.6.11"} for the diagnostics. */
    private static String flywheelUnsupported() {
        try {
            var mods = net.neoforged.fml.loading.FMLLoader.getLoadingModList();
            var file = mods == null ? null : mods.getModFileById("flywheel");
            if (file == null) return null;
            Path hook = file.getFile().findResource(FLYWHEEL_HOOK_CLASS);
            if (Files.isRegularFile(hook) && declaresStaticBooleanMethod(Files.readAllBytes(hook), FLYWHEEL_HOOK_METHOD)) return null;
            return "flywheel " + file.versionString();
        } catch (IOException | RuntimeException | LinkageError unknown) {
            return "flywheel";
        }
    }

    /** @param requested the user asked for it; @param active it runs; @param conflict mod that prevents it, if any */
    public record Decision(boolean requested, boolean active, String conflict) {}

    private static volatile Decision decision;

    /** Read once per process (the mixins that depend on it are applied once). */
    public static Decision decision() {
        Decision current = decision;
        if (current == null) {
            Properties file = new Properties();
            Path path = path();
            if (path == null) file.setProperty(KEY, "false"); // outside the game (unit tests): hybrid
            if (path != null && Files.isRegularFile(path)) {
                try (Reader reader = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
                    file.load(reader);
                } catch (IOException | RuntimeException ignored) {
                    // Hybrid mode.
                }
            }
            current = resolve(file, Boolean.getBoolean("direct.phase1.shadow"), Dx12Mode::loaded, flywheelUnsupported());
            decision = current;
            org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger("Direct backend");
            if (current.active()) log.info("Direct backend: DX12 only (the whole frame is drawn and shown by DX12 while a shader pack"
                    + " or DX12 effect uses it; OpenGL draws and shows it otherwise){}",
                    flywheelLoaded() ? "; Flywheel switched to its 'off' backend so Create draws through Minecraft's renderer" : "");
            else if (current.requested() && !file.containsKey(KEY)) log.info("Direct backend: hybrid OpenGL/DX12 (DX12 only is the default, but installed mod '{}' draws outside Minecraft's renderer)", current.conflict());
            else if (current.requested()) log.warn("Direct backend: DX12 only was requested but stays off, incompatible with installed mod '{}'; using the hybrid OpenGL/DX12 mode", current.conflict());
            else log.info("Direct backend: hybrid OpenGL/DX12 (dx12.only=false in {})", FILE_NAME);
        }
        return current;
    }

    /** DX12 renders the frame (the backend and its mixins are on). */
    public static boolean active() { return decision().active(); }

    /** What the file says now, for the panel (it changes only the next start). */
    public static boolean requestedInFile() {
        Properties file = new Properties();
        Path path = path();
        if (path == null || !Files.isRegularFile(path)) return true;
        try (Reader reader = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
            file.load(reader);
        } catch (IOException | RuntimeException exception) {
            return false;
        }
        return Boolean.parseBoolean(file.getProperty(KEY, "true").trim());
    }

    /** Takes effect on the next start. */
    public static void write(boolean enabled) throws IOException {
        Path path = path();
        if (path == null) throw new IOException("No config directory");
        Files.createDirectories(path.getParent());
        try (Writer writer = Files.newBufferedWriter(path, StandardCharsets.UTF_8)) {
            writer.write("# Direct backend. Restart Minecraft after editing.\n");
            writer.write("# true: the whole frame, GUI included, is drawn and shown by DX12 (no OpenGL/DX12 hand-offs).\n");
            writer.write("# Ignored (hybrid mode stays) while a mod that draws outside Minecraft's renderer is installed.\n");
            writer.write(KEY + "=" + enabled + "\n");
        }
    }

    private static Path path() {
        try {
            return net.neoforged.fml.loading.FMLPaths.CONFIGDIR.get().resolve(FILE_NAME);
        } catch (RuntimeException | LinkageError notLoaded) {
            return null;
        }
    }

    /**
     * Flywheel (Create) is supported: in this mode it is switched to its "off" backend, the path it already takes with
     * an Iris shader pack, so Create draws through Minecraft's renderer (FlywheelShaderPackMixin).
     */
    public static boolean flywheelLoaded() { return loaded("flywheel"); }

    private static boolean loaded(String id) {
        try {
            var mods = net.neoforged.fml.loading.FMLLoader.getLoadingModList();
            return mods != null && mods.getModFileById(id) != null;
        } catch (RuntimeException | LinkageError notLoaded) {
            return false;
        }
    }
}
