package com.redondoguibi.direct.optimization;

import static org.junit.jupiter.api.Assertions.*;

import java.util.HashMap;
import java.util.Map;
import java.util.Random;

import org.junit.jupiter.api.Test;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeManager;

class ClientBiomesTest {
    @SuppressWarnings("unchecked")
    private static Holder<Biome> holder(int id) {
        return (Holder<Biome>) (Holder<?>) Holder.direct("biome" + id);
    }

    @Test
    void cacheServesOnlyTheEpochAnEntryWasComputedIn() {
        var cache = new ClientBiomes.Cache(64);
        int[] calls = {0};
        Map<Long, Holder<Biome>> world = new HashMap<>();
        java.util.function.LongFunction<Holder<Biome>> source = key -> {
            calls[0]++;
            return world.computeIfAbsent(key, k -> holder((int) (k & 0xFFFF)));
        };
        Holder<Biome> first = cache.get(5, 1, source);
        assertSame(first, cache.get(5, 1, source));
        assertEquals(1, calls[0], "second read is a hit");
        world.put(5L, holder(99));
        assertEquals(holder(99).value(), cache.get(5, 2, source).value(), "a new epoch recomputes");
        assertEquals(2, calls[0]);
        // Colliding keys never answer for each other.
        Random random = new Random(1);
        for (int i = 0; i < 20_000; i++) {
            long key = random.nextInt(4096);
            assertSame(world.computeIfAbsent(key, k -> holder((int) (k & 0xFFFF))), cache.get(key, 2, source));
        }
    }

    @Test
    void aValueRacingWithAChunkChangeIsDroppedAfterIt() {
        var cache = new ClientBiomes.Cache(16);
        int[] epoch = {7};
        // The lookup starts in epoch 7; the chunk changes (epoch 8) while it computes.
        Holder<Biome> stale = cache.get(3, epoch[0], key -> { epoch[0] = 8; return holder(1); });
        assertEquals("biome1", stale.value());
        // Tagged with epoch 7, it is not served in epoch 8.
        Holder<Biome> fresh = cache.get(3, epoch[0], key -> holder(2));
        assertEquals("biome2", fresh.value());
    }

    /** The ambient-particle skip relies on getBiome answering the noise biome of one of the 8 cells around (pos-2)/4. */
    @Test
    void getBiomeOnlyReadsTheEightCellsAroundThePosition() {
        Random random = new Random(11);
        for (int trial = 0; trial < 50_000; trial++) {
            int[] read = new int[3];
            BiomeManager manager = new BiomeManager((x, y, z) -> {
                read[0] = x; read[1] = y; read[2] = z;
                return holder(0);
            }, random.nextLong());
            int x = random.nextInt(60_000_000) - 30_000_000, y = random.nextInt(4096) - 2048, z = random.nextInt(60_000_000) - 30_000_000;
            manager.getBiome(new BlockPos(x, y, z));
            int qx = (x - 2) >> 2, qy = (y - 2) >> 2, qz = (z - 2) >> 2;
            assertTrue(read[0] == qx || read[0] == qx + 1, "x cell");
            assertTrue(read[1] == qy || read[1] == qy + 1, "y cell");
            assertTrue(read[2] == qz || read[2] == qz + 1, "z cell");
        }
    }
}
