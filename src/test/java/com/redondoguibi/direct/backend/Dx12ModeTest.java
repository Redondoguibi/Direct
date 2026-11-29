package com.redondoguibi.direct.backend;

import static org.junit.jupiter.api.Assertions.*;

import java.util.Properties;
import java.util.Set;

import org.junit.jupiter.api.Test;

class Dx12ModeTest {
    private static Properties file(String value) {
        Properties properties = new Properties();
        if (value != null) properties.setProperty(Dx12Mode.KEY, value);
        return properties;
    }

    @Test
    void hybridUnlessRequested() {
        assertEquals(new Dx12Mode.Decision(false, false, null), Dx12Mode.resolve(file("false"), false, id -> false));
        assertEquals(new Dx12Mode.Decision(false, false, null), Dx12Mode.resolve(file("garbage"), false, id -> false));
    }

    @Test
    void requestedByFileOrHarnessFlag() {
        assertEquals(new Dx12Mode.Decision(true, true, null), Dx12Mode.resolve(file(" true "), false, id -> false));
        assertEquals(new Dx12Mode.Decision(true, true, null), Dx12Mode.resolve(file(null), true, id -> false));
        // DX12 only is the default: no file, or a file without the key.
        assertEquals(new Dx12Mode.Decision(true, true, null), Dx12Mode.resolve(file(null), false, id -> false));
    }

    @Test
    void anIncompatibleModKeepsHybridButRemembersTheRequest() {
        for (String mod : Dx12Mode.INCOMPATIBLE) {
            var decision = Dx12Mode.resolve(file("true"), false, Set.of(mod)::contains);
            assertTrue(decision.requested());
            assertFalse(decision.active(), mod);
            assertEquals(mod, decision.conflict());
        }
        assertTrue(Dx12Mode.resolve(file("true"), false, Set.of("jade", "jei")::contains).active());
        // Flywheel (Create) is handled by switching it to its "off" backend, not by refusing the mode.
        assertTrue(Dx12Mode.resolve(file("true"), false, Set.of("flywheel", "create")::contains).active());
        assertTrue(Dx12Mode.resolve(file("true"), false, Set.of("flywheel", "create")::contains, null).active());
    }

    @Test
    void aFlywheelWithoutTheHookedSwitchKeepsHybrid() {
        var decision = Dx12Mode.resolve(file("true"), false, Set.of("flywheel", "create")::contains, "flywheel 0.6.11");
        assertTrue(decision.requested());
        assertFalse(decision.active());
        assertEquals("flywheel 0.6.11", decision.conflict());
        // Only matters while Flywheel is installed.
        assertTrue(Dx12Mode.resolve(file("true"), false, id -> false, "flywheel").active());
        // A real renderer conflict is still named first.
        assertEquals("sodium", Dx12Mode.resolve(file("true"), false, Set.of("flywheel", "sodium")::contains, "flywheel").conflict());
    }

    private static byte[] helperClass(String method, String descriptor, int access) {
        var writer = new org.objectweb.asm.ClassWriter(0);
        writer.visit(org.objectweb.asm.Opcodes.V21, org.objectweb.asm.Opcodes.ACC_PUBLIC,
                "dev/engine_room/flywheel/lib/util/ShadersModHelper", null, "java/lang/Object", null);
        // A field with a long constant (two constant-pool slots) and an attribute, as in the real class.
        writer.visitField(org.objectweb.asm.Opcodes.ACC_PUBLIC | org.objectweb.asm.Opcodes.ACC_STATIC | org.objectweb.asm.Opcodes.ACC_FINAL,
                "IS_IRIS_LOADED", "J", null, 42L).visitEnd();
        writer.visitMethod(org.objectweb.asm.Opcodes.ACC_PUBLIC | org.objectweb.asm.Opcodes.ACC_STATIC | org.objectweb.asm.Opcodes.ACC_ABSTRACT,
                "isRenderingShadowPass", "()Z", null, null).visitEnd();
        writer.visitMethod(access, method, descriptor, null, null).visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    @Test
    void theFlywheelHookNeedsAStaticBooleanMethod() {
        int publicStatic = org.objectweb.asm.Opcodes.ACC_PUBLIC | org.objectweb.asm.Opcodes.ACC_STATIC
                | org.objectweb.asm.Opcodes.ACC_ABSTRACT; // no code needed for the check
        assertTrue(Dx12Mode.declaresStaticBooleanMethod(helperClass("isShaderPackInUse", "()Z", publicStatic), Dx12Mode.FLYWHEEL_HOOK_METHOD));
        assertFalse(Dx12Mode.declaresStaticBooleanMethod(helperClass("isShaderPackInUse", "()Z", org.objectweb.asm.Opcodes.ACC_PUBLIC), "isShaderPackInUse"));
        assertFalse(Dx12Mode.declaresStaticBooleanMethod(helperClass("isShaderPackInUse", "(I)Z", publicStatic), "isShaderPackInUse"));
        assertFalse(Dx12Mode.declaresStaticBooleanMethod(helperClass("isIrisLoaded", "()Z", publicStatic), "isShaderPackInUse"));
        assertFalse(Dx12Mode.declaresStaticBooleanMethod(new byte[] {1, 2, 3}, "isShaderPackInUse"));
    }
}
