package com.redondoguibi.direct.optimization;

import java.util.function.Predicate;

import com.mojang.blaze3d.systems.RenderSystem;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.QuartPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;

/**
 * Client-side biome lookups answered without the full chunk walk, always with vanilla's result.
 *
 * <p>{@link #epoch} changes whenever the biomes the client can see may change: a chunk enters, leaves or is replaced
 * in the client chunk storage, a loaded chunk is refilled from a packet, biomes are replaced by a packet, or a new
 * client level is created. Cached biomes are tagged with the epoch read before they were computed, so a lookup racing
 * with a chunk change is never served afterwards.
 */
public final class ClientBiomes {
    private static volatile int epoch = 1;

    private ClientBiomes() {}

    public static int epoch() { return epoch; }

    /** Some client biome may have changed. */
    public static void invalidate() { epoch++; }

    // ---- Quart cells for sky and fog colour (render thread) ------------------------------------------------------

    /** Biome of a quart cell, as {@code BiomeManager.getNoiseBiomeAtQuart} would return it. */
    public interface QuartSource { Holder<Biome> get(int x, int y, int z); }

    private static final Cache QUART_CACHE = new Cache(1024); // sky and fog read the same 6x6x6 cells every frame

    /** Render thread only (other threads go straight to the source). */
    public static Holder<Biome> quart(int x, int y, int z, QuartSource source) {
        if (!RenderSystem.isOnRenderThread()) return source.get(x, y, z);
        return QUART_CACHE.get(BlockPos.asLong(x, y, z), epoch, key -> source.get(x, y, z));
    }

    // ---- Block positions for biome colour blending (meshing threads) ---------------------------------------------

    /** Biome at a block position, as {@code LevelReader.getBiome} would return it. */
    public interface BlockSource { Holder<Biome> get(BlockPos pos); }

    /**
     * Direct-mapped cache of biomes by packed position. An entry is served only for the epoch it was computed in, and
     * that epoch is read before computing, so a value that raced with a chunk change is dropped at the next lookup.
     */
    static final class Cache {
        final long[] keys;
        final int[] epochs;
        final Holder<Biome>[] values;
        final int mask;

        @SuppressWarnings("unchecked")
        Cache(int slots) {
            keys = new long[slots];
            epochs = new int[slots];
            values = new Holder[slots];
            mask = slots - 1;
        }

        Holder<Biome> get(long key, int current, java.util.function.LongFunction<Holder<Biome>> source) {
            int slot = (int) mix(key) & mask;
            Holder<Biome> cached = values[slot];
            if (cached != null && epochs[slot] == current && keys[slot] == key) return cached;
            Holder<Biome> value = source.apply(key);
            keys[slot] = key;
            values[slot] = value;
            epochs[slot] = current;
            return value;
        }
    }

    // A section build reads each position about 25 times (blend radius 2): one cache per meshing thread.
    private static final ThreadLocal<Cache> BLOCK_CACHES = ThreadLocal.withInitial(() -> new Cache(8192));

    public static Holder<Biome> block(BlockPos pos, BlockSource source) {
        return BLOCK_CACHES.get().get(pos.asLong(), epoch, key -> source.get(pos));
    }

    // ---- Ambient biome particles (render thread, ClientLevel.doAnimateTick) --------------------------------------

    /** On LevelChunkSection: whether its biome palette can hold a biome with an ambient particle. */
    public interface SectionAmbient { boolean direct$mayHaveAmbientBiome(Predicate<Holder<Biome>> ambient); }

    public static final Predicate<Holder<Biome>> HAS_AMBIENT = holder -> holder.value().getAmbientParticle().isPresent();

    /** What the level answers for biomes of chunks it does not have. */
    public interface Level {
        LevelChunk direct$loadedChunk(int chunkX, int chunkZ);
        Holder<Biome> direct$uncachedBiome();
        int direct$minQuartY();
        int direct$maxQuartY();
    }

    /**
     * Whether {@code BiomeManager.getBiome(pos)} is certain to return a biome without an ambient particle. That method
     * returns the noise biome of one of the eight quart cells around (pos - 2) / 4; if no section holding any of them
     * can contain such a biome (by its palette, conservatively), none of them is one.
     */
    public static boolean noAmbientParticle(Level level, BlockPos pos) {
        int qx = (pos.getX() - 2) >> 2, qy = (pos.getY() - 2) >> 2, qz = (pos.getZ() - 2) >> 2;
        int minY = level.direct$minQuartY(), maxY = level.direct$maxQuartY();
        for (int dx = 0; dx < 2; dx++) {
            for (int dz = 0; dz < 2; dz++) {
                int cellX = qx + dx, cellZ = qz + dz;
                // Two cells in the same section column are checked once.
                if (dx == 1 && (cellX >> 2) == (qx >> 2)) continue;
                if (dz == 1 && (cellZ >> 2) == (qz >> 2)) continue;
                LevelChunk chunk = level.direct$loadedChunk(QuartPos.toSection(cellX), QuartPos.toSection(cellZ));
                if (chunk == null) {
                    if (HAS_AMBIENT.test(level.direct$uncachedBiome())) return false;
                    continue;
                }
                for (int dy = 0; dy < 2; dy++) {
                    int cellY = Math.max(minY, Math.min(maxY, qy + dy)); // ChunkAccess.getNoiseBiome clamps
                    LevelChunkSection section = chunk.getSection(chunk.getSectionIndex(QuartPos.toBlock(cellY)));
                    if (((SectionAmbient) (Object) section).direct$mayHaveAmbientBiome(HAS_AMBIENT)) return false;
                }
            }
        }
        return true;
    }

    private static long mix(long key) {
        key ^= key >>> 33;
        key *= 0xff51afd7ed558ccdL;
        key ^= key >>> 33;
        return key;
    }
}
