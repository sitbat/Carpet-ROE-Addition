package dev.roe.carpet.addition.checkpoint;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.storage.RegionStorageInfo;
import net.minecraft.world.level.storage.LevelResource;

/**
 * One forced native world save. The server thread closes the scope after draining its observed writes.
 */
final class CheckpointSaveFailures {
    private final MinecraftServer server;
    private final Path world;
    private final AtomicReference<IOException> failure = new AtomicReference<>();
    private final List<CompletableFuture<?>> terrainWrites = new ArrayList<>();
    private final Set<ChunkAccess> dirtyChunks = ConcurrentHashMap.newKeySet();
    private final Set<TerrainLocation> failedTerrain = ConcurrentHashMap.newKeySet();

    CheckpointSaveFailures(MinecraftServer server) {
        this.server = server;
        world = server.getWorldPath(LevelResource.ROOT).toAbsolutePath().normalize();
    }

    boolean owns(Path path) {
        return path.toAbsolutePath().normalize().startsWith(world);
    }

    void savedDataFailed(Path path, Throwable cause) {
        fail("saved data " + world.relativize(path.toAbsolutePath().normalize()), cause);
    }

    void regionFailed(RegionStorageInfo storage, ChunkPos pos, Throwable cause) {
        fail(storage.type() + " " + pos + " in " + storage.dimension().identifier(), cause);
        if ("chunk".equals(storage.type())) {
            failedTerrain.add(new TerrainLocation(storage.dimension(), pos));
        }
    }

    void terrainSerializationFailed(ChunkAccess chunk) {
        dirtyChunks.add(chunk);
    }

    void watchTerrainWrite(RegionStorageInfo storage, ChunkAccess chunk, CompletableFuture<Void> write) {
        // Vanilla marks the chunk clean before serializing it and may lose a fast failure
        // before its worker snapshots the pending writes for synchronize().
        terrainWrites.add(write.handle((unused, cause) -> {
            if (cause != null) {
                regionFailed(storage, chunk.getPos(), cause);
                dirtyChunks.add(chunk);
            }
            return null;
        }));
    }

    void verify() throws IOException {
        for (CompletableFuture<?> write : terrainWrites) {
            write.join();
        }
        IOException error = failure.get();
        if (error == null) {
            return;
        }
        // Mark dirty after the native save loop is over. Retrying from an I/O thread can
        // corrupt the chunk map; marking inside the save loop can spin on a persistent fault.
        Set<ChunkAccess> retry = new HashSet<>(dirtyChunks);
        for (TerrainLocation location : failedTerrain) {
            var level = server.getLevel(location.dimension());
            if (level != null) {
                var holder = level.getChunkSource().chunkMap.getUpdatingChunkIfPresent(location.pos().pack());
                if (holder != null && holder.getLatestChunk() != null) {
                    retry.add(holder.getLatestChunk());
                }
            }
        }
        retry.forEach(ChunkAccess::markUnsaved);
        throw error;
    }

    private void fail(String source, Throwable cause) {
        String message = "World persistence failed for " + source;
        if (cause.getMessage() != null) {
            message += ": " + cause.getMessage();
        }
        failure.compareAndSet(null, new IOException(message, cause));
    }

    private record TerrainLocation(ResourceKey<Level> dimension, ChunkPos pos) {}
}
