package com.absolutenarwhal.largeoreveins.worldgen;

import com.absolutenarwhal.largeoreveins.Config;
import com.absolutenarwhal.largeoreveins.veindata.OreVeinConfig;
import com.absolutenarwhal.largeoreveins.veindata.OreVeinConfigLoader;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.QuartPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.TagKey;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.chunk.LevelChunk;
import net.neoforged.neoforge.event.level.ChunkEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;

import java.util.*;
import java.util.concurrent.ConcurrentLinkedQueue;

public class OreVeinGenerator {
    private static final int VEIN_CHUNK_RADIUS = 3;

    private static final Map<ResourceLocation, Set<Long>> ROLLED_CHUNKS = new HashMap<>();
    private static final Map<ResourceLocation, Map<Long, VeinOrigin>> VEIN_ORIGINS = new HashMap<>();

    private static final Queue<Map.Entry<ResourceLocation, ChunkPos>> PENDING =
            new ConcurrentLinkedQueue<>();

    public static void clearGeneratedChunks() {
        PENDING.clear();
        ROLLED_CHUNKS.clear();
        VEIN_ORIGINS.clear();
    }

    public static void onChunkLoad(ChunkEvent.Load event) {
        if (!(event.getChunk() instanceof LevelChunk)) return;
        if (!(event.getLevel() instanceof ServerLevel level)) return;

        ChunkPos pos = event.getChunk().getPos();

        // dont regen veins on reload
        if (PlacedChunksSavedData.get(level).isPlaced(pos)) return;

        PENDING.add(Map.entry(level.dimension().location(), pos));
    }

    public static void onServerTick(ServerTickEvent.Post event) {
        int processed = 0;
        while (!PENDING.isEmpty() && processed < Config.CHUNKS_PER_TICK.getAsInt()) {
            Map.Entry<ResourceLocation, ChunkPos> entry = PENDING.poll();
            if (entry == null) break;

            ResourceLocation dimension = entry.getKey();
            ChunkPos pos = entry.getValue();

            ServerLevel level = event.getServer().getLevel(
                    ResourceKey.create(Registries.DIMENSION, dimension)
            );
            if (level == null) continue;

            // in case it was processed while sitting in the queue
            if (PlacedChunksSavedData.get(level).isPlaced(pos)) continue;
            if (!level.hasChunk(pos.x, pos.z)) continue;

            processChunk(pos, dimension, level);
            processed++;
        }
    }

    private static void processChunk(ChunkPos pos, ResourceLocation dimension, ServerLevel level) {
        List<OreVeinConfig> candidates = OreVeinConfigLoader.getVeinsForDimension(dimension);

        if (OreVeinConfigLoader.getAllVeins().isEmpty()) {
            PENDING.add(Map.entry(dimension, pos)); // configs not loaded yet
            return;
        }
        if (candidates.isEmpty()) return; // skip for this dimension

        LevelChunk chunk = level.getChunk(pos.x, pos.z);

        for (int dx = -VEIN_CHUNK_RADIUS; dx <= VEIN_CHUNK_RADIUS; dx++) {
            for (int dz = -VEIN_CHUNK_RADIUS; dz <= VEIN_CHUNK_RADIUS; dz++) {
                ChunkPos originPos = new ChunkPos(pos.x + dx, pos.z + dz);

                Optional<VeinOrigin> maybeOrigin = originFor(originPos, dimension, level, candidates);
                if (maybeOrigin.isEmpty()) continue;
                VeinOrigin origin = maybeOrigin.get();

                OreVeinConfig vein = OreVeinConfigLoader.getVein(origin.veinId()).orElse(null);
                if (vein == null || !vein.enabled()) continue;

                Random random = seededRandom(level.getSeed(), originPos.x, originPos.z, dimension);
                VeinPlacer.placeInChunk(vein, origin.origin(), chunk, random);
            }
        }

        PlacedChunksSavedData.get(level).markPlaced(pos);
    }

    private static Optional<VeinOrigin> originFor(ChunkPos pos, ResourceLocation dim,
                                                  ServerLevel level, List<OreVeinConfig> candidates) {
        Holder<Biome> biome = level.getChunkSource().getGenerator().getBiomeSource()
                .getNoiseBiome(QuartPos.fromBlock(pos.getMiddleBlockX()),
                        QuartPos.fromBlock(level.getSeaLevel()),
                        QuartPos.fromBlock(pos.getMiddleBlockZ()),
                        level.getChunkSource().randomState().sampler());
        Random random = seededRandom(level.getSeed(), pos.x, pos.z, dim);

        if (random.nextInt(Config.CHUNKS_PER_VEIN.getAsInt()) != 0) return Optional.empty();
        OreVeinConfig selected = selectWeighted(candidates, random, biome, level);
        if (selected == null) return Optional.empty();

        int x = pos.getMinBlockX() + random.nextInt(16);
        int z = pos.getMinBlockZ() + random.nextInt(16);
        int y = selected.minY() + random.nextInt(Math.max(1, selected.maxY() - selected.minY()));

        return Optional.of(new VeinOrigin(selected.id(), new BlockPos(x, y, z)));
    }

    private static OreVeinConfig selectWeighted(List<OreVeinConfig> candidates, Random random, Holder<Biome> biome, ServerLevel level) {
        int totalWeight = candidates.stream()
            .mapToInt(v -> resolveWeight(v, biome))
            .sum();

        if (totalWeight <= 0) return null;

        int roll = random.nextInt(totalWeight);
        int cursor = 0;
        for (OreVeinConfig vein : candidates) {
            cursor += resolveWeight(vein, biome);
            if (roll < cursor) return vein;
        }
        return null;
    }

    private static int resolveWeight(OreVeinConfig vein, Holder<Biome> biome) {
        for (Map.Entry<String, Integer> entry : vein.biomeWeights().entrySet()) {
            String key = entry.getKey();
            if (key.startsWith("#")) {
                ResourceLocation tagId = ResourceLocation.parse(key.substring(1));
                TagKey<Biome> tag = TagKey.create(Registries.BIOME, tagId);
                if (biome.is(tag)) return entry.getValue();
            } else {
                ResourceLocation biomeId = ResourceLocation.parse(key);
                if (biome.is(ResourceKey.create(Registries.BIOME, biomeId))) {
                    return entry.getValue();
                }
            }
        }
        return vein.defaultWeight();
    }

    private static Random seededRandom(long worldSeed, int chunkX, int chunkZ, ResourceLocation dimension) {
        long seed = worldSeed
            ^ ((long) chunkX * 341873128712L)
            ^ ((long) chunkZ * 132897987541L)
            ^ dimension.toString().hashCode();
        return new Random(seed);
    }
}
