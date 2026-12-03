package dev.roe.carpet.addition.checkpoint.storage;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.chunk.storage.SerializableChunkData;

/** Captures the scheduler's loaded terrain without loading another chunk. */
public final class FixedC2meActiveTerrain {
    private static final int MAX_HOLDERS = 16_384;
    private static final long ACTIVE_MASK = 0xffff_ffffL;
    private static final long BEGIN = (1L << 32) + 1;
    private static final AtomicLong CHUNK_ACTIONS = new AtomicLong();
    private static final AtomicLong LIGHT_PUBLICATIONS = new AtomicLong();

    private FixedC2meActiveTerrain() {}

    public static void beginChunkAction() {
        CHUNK_ACTIONS.getAndAdd(BEGIN);
    }

    public static void endChunkAction() {
        CHUNK_ACTIONS.decrementAndGet();
    }

    public static void beginLightPublication() {
        LIGHT_PUBLICATIONS.getAndAdd(BEGIN);
    }

    public static void endLightPublication() {
        LIGHT_PUBLICATIONS.decrementAndGet();
    }

    /** Checkpoint events and actors use chunk state. Light data is acquired in the terrain cut. */
    public static long checkpointChunkEpoch() throws IOException {
        long chunks = CHUNK_ACTIONS.get();
        if ((chunks & ACTIVE_MASK) != 0) {
            throw new TransitionInProgress();
        }
        return chunks;
    }

    /** No snapshot work has begun and a later simulation boundary may be eligible. */
    public static final class TransitionInProgress extends IOException {
        private TransitionInProgress() {
            super("C2ME chunk state is in transition while starting the checkpoint");
        }
    }

    record Fence(long chunks, long light) {
        static Fence open() throws IOException {
            long chunks = CHUNK_ACTIONS.get();
            long light = LIGHT_PUBLICATIONS.get();
            if ((chunks & ACTIVE_MASK) != 0 || (light & ACTIVE_MASK) != 0) {
                throw new IOException("C2ME terrain or light is in transition during terrain capture");
            }
            return new Fence(chunks, light);
        }

        void verify() throws IOException {
            if (chunks != CHUNK_ACTIONS.get() || light != LIGHT_PUBLICATIONS.get()) {
                throw new IOException("C2ME terrain or light changed during the cut");
            }
        }
    }

    public record DimensionCount(ResourceKey<Level> dimension, int full, int partial, int emptyHolders) {}

    public record Cut(long tick, List<DimensionCount> dimensions, List<Resident> residents) {
        public Cut {
            dimensions = List.copyOf(dimensions);
            residents = List.copyOf(residents);
        }
    }

    public static final class Resident {
        private final ResourceKey<Level> dimension;
        private final SerializableChunkData detached;

        private Resident(ResourceKey<Level> dimension, SerializableChunkData detached) {
            this.dimension = dimension;
            this.detached = detached;
        }

        public ResourceKey<Level> dimension() {
            return dimension;
        }

        public ChunkPos position() {
            return detached.chunkPos();
        }

        /** Invoke on the archive worker after the game thread has returned. */
        public CompoundTag encode() {
            return detached.write();
        }
    }

    /** The supplied caller runs at the end of a complete tick. Cold slots are handled separately. */
    public static Cut captureForVerification(MinecraftServer server, long deadlineNanos) throws IOException {
        if (!server.isSameThread() || !FixedC2meDistribution.enabled()) {
            throw new IOException("Fixed C2ME terrain capture requires its attested server thread");
        }
        if (!FixedC2meDistribution.verifiedLighting()) {
            throw new IOException("The lighting replacement has no verified snapshot boundary");
        }

        long tick = server.overworld().getGameTime();
        Fence fence = Fence.open();
        for (var level : server.getAllLevels()) {
            NativeCutDeadline.require(deadlineNanos, "C2ME pre-cut light");
            FixedScalableLuxAccess.requireDrained(level);
        }
        List<FixedC2meAccess.Inventory> inventories = new ArrayList<>();
        List<DimensionCount> dimensions = new ArrayList<>();
        List<Resident> residents = new ArrayList<>();
        int remaining = MAX_HOLDERS;
        for (var level : server.getAllLevels()) {
            requireTime(deadlineNanos);
            var inventory = FixedC2meAccess.inventory(level, remaining, deadlineNanos);
            remaining -= inventory.holders().size();
            inventories.add(inventory);
            int full = 0;
            int partial = 0;
            int emptyHolders = 0;
            for (var entry : inventory.holders()) {
                requireTime(deadlineNanos);
                fence.verify();
                var observed = entry.observation();
                var chunk = observed.chunk();
                if (observed.changing() || observed.broken()) {
                    throw new IOException("Unstable C2ME holder " + level.dimension().identifier() + " " + entry.position());
                }
                if (chunk == null && observed.reached() == null) {
                    // An idle holder never grants permission to drop an existing disk slot.
                    // The cold terrain planner remains responsible for its coordinate.
                    emptyHolders++;
                    continue;
                }
                if (chunk == null || !entry.position().equals(chunk.getPos()) || !chunk.canBeSerialized()) {
                    throw new IOException("Invalid C2ME payload " + level.dimension().identifier() + " " + entry.position());
                }
                if (chunk.getClass() == LevelChunk.class && observed.reached() == ChunkStatus.FULL
                        && chunk.getPersistedStatus() == ChunkStatus.FULL) {
                    full++;
                } else if (chunk.getClass() == ProtoChunk.class && observed.reached() != null
                        && chunk.getPersistedStatus() != ChunkStatus.FULL) {
                    partial++;
                } else {
                    throw new IOException("Unsupported C2ME holder " + level.dimension().identifier() + " " + entry.position());
                }
                var detached = SerializableChunkData.copyOf(level, chunk);
                FixedC2meTerrain.detachTags(detached, deadlineNanos);
                residents.add(new Resident(level.dimension(), detached));
            }
            dimensions.add(new DimensionCount(level.dimension(), full, partial, emptyHolders));
        }

        for (var inventory : inventories) {
            NativeCutDeadline.require(deadlineNanos, "C2ME holder inventory verification");
            inventory.requireUnchanged();
        }
        for (var level : server.getAllLevels()) {
            NativeCutDeadline.require(deadlineNanos, "C2ME post-cut light");
            FixedScalableLuxAccess.requireDrained(level);
        }
        fence.verify();
        requireTime(deadlineNanos);
        return new Cut(tick, dimensions, residents);
    }

    private static void requireTime(long deadlineNanos) throws IOException {
        if (System.nanoTime() - deadlineNanos >= 0) {
            throw new IOException("The loaded terrain cut exceeded its time budget");
        }
    }
}
