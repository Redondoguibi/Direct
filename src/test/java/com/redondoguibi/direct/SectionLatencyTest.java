package com.redondoguibi.direct;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.io.InputStream;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.ClassNode;

class SectionLatencyTest {
    @Test
    void nearestRankPercentiles() {
        SectionLatency.Series series = new SectionLatency.Series();
        assertTrue(Double.isNaN(series.percentileMillis(0.5)));
        assertEquals("n=0", series.summary());
        for (int i = 1000; i >= 1; i--) series.add(i * 1_000_000L); // 1..1000 ms, out of order, past the first growth
        assertEquals(1000, series.size());
        assertEquals(500.0, series.percentileMillis(0.5));
        assertEquals(950.0, series.percentileMillis(0.95));
        assertEquals(1000.0, series.percentileMillis(1.0));
        assertEquals(1.0, series.percentileMillis(0.0));
        assertEquals("n=1000 p50=500.0 p95=950.0 max=1000.0 ms", series.summary());
        series.clear();
        series.add(7_500_000L);
        assertEquals(7.5, series.percentileMillis(0.95));
    }

    /** The hooks are {@code required}: with the switch on, a missing target would stop the game. */
    @Test
    void hookTargetsExist() throws IOException {
        ClassNode section;
        try (InputStream stream = getClass().getClassLoader()
                .getResourceAsStream("net/minecraft/client/renderer/chunk/SectionRenderDispatcher$RenderSection.class")) {
            assertNotNull(stream);
            section = new ClassNode();
            new ClassReader(stream).accept(section, 0);
        }
        for (String target : new String[] {"setDirty(Z)V", "reset()V",
                "createCompileTask(Lnet/minecraft/client/renderer/chunk/RenderRegionCache;)"
                        + "Lnet/minecraft/client/renderer/chunk/SectionRenderDispatcher$RenderSection$CompileTask;",
                "setCompiled(Lnet/minecraft/client/renderer/chunk/SectionRenderDispatcher$CompiledSection;)V"}) {
            assertTrue(section.methods.stream().anyMatch(m -> (m.name + m.desc).equals(target)), target + " not found; methods: "
                    + section.methods.stream().map(m -> m.name + m.desc).toList());
        }
    }
}
