package dev.roe.carpet.addition.checkpoint.storage;

import java.io.IOException;
import java.util.Set;
import java.util.UUID;
import net.minecraft.server.MinecraftServer;

/** Selects the native world owners at one verified tick. Publication requires a separate baseline. */
public final class FixedC2meNativeCut implements AutoCloseable {
    private final FixedC2meActiveTerrain.Cut residentTerrain;
    private final FixedC2meTerrain.ColdCut coldTerrain;
    private final CheckpointEntityPoi.Capture entitiesAndPoi;
    private final FixedCheckpointAux.Snapshot auxiliary;
    private final Timing timing;

    public record Timing(long residentTerrain, long coldTerrain, long auxiliary, long entitiesAndPoi) {}

    private FixedC2meNativeCut(FixedC2meActiveTerrain.Cut residentTerrain, FixedC2meTerrain.ColdCut coldTerrain,
                               CheckpointEntityPoi.Capture entitiesAndPoi, FixedCheckpointAux.Snapshot auxiliary,
                               Timing timing) {
        this.residentTerrain = residentTerrain;
        this.coldTerrain = coldTerrain;
        this.entitiesAndPoi = entitiesAndPoi;
        this.auxiliary = auxiliary;
        this.timing = timing;
    }

    /** Start tracking chunk state before reading checkpoint actors and scheduled events. */
    public static FixedC2meNativeCut select(MinecraftServer server, UUID batch, Set<UUID> checkpointFakePlayers,
                                          long checkpointChunkEpoch, long deadline)
            throws IOException {
        if (!server.isSameThread()) {
            throw new IOException("The native cut requires the game thread");
        }
        NativeCutDeadline.require(deadline, "C2ME cut fence");
        var fence = FixedC2meActiveTerrain.Fence.open();
        if (fence.chunks() != checkpointChunkEpoch) {
            throw new IOException("C2ME chunk state changed during checkpoint capture");
        }
        long tick = server.overworld().getGameTime();
        long terrainStart = System.nanoTime();
        var resident = FixedC2meActiveTerrain.captureForVerification(server, deadline);
        long coldStart = System.nanoTime();
        NativeCutDeadline.require(deadline, "C2ME cold terrain");
        var cold = FixedC2meTerrain.selectColdOutsideResidents(server, resident, deadline);
        try {
            long auxiliaryStart = System.nanoTime();
            NativeCutDeadline.require(deadline, "native auxiliary data");
            var auxiliary = FixedCheckpointAux.captureForVerification(server, tick, batch, deadline);
            long entityStart = System.nanoTime();
            NativeCutDeadline.require(deadline, "native entities and POI");
            var entitiesAndPoi = CheckpointEntityPoi.capture(server, deadline, checkpointFakePlayers);
            long finished = System.nanoTime();
            fence.verify();
            if (resident.tick() != tick || server.overworld().getGameTime() != tick
                    || System.nanoTime() - deadline >= 0) {
                throw new IOException("The native world cut exceeded its tick or time boundary");
            }
            cold.requireHealthy();
            entitiesAndPoi.requireHealthy();
            var timing = new Timing(coldStart - terrainStart, auxiliaryStart - coldStart,
                    entityStart - auxiliaryStart, finished - entityStart);
            return new FixedC2meNativeCut(resident, cold, entitiesAndPoi, auxiliary, timing);
        } catch (IOException | RuntimeException error) {
            cold.close();
            throw error;
        }
    }

    public FixedC2meActiveTerrain.Cut residentTerrain() {
        return residentTerrain;
    }

    public FixedC2meTerrain.ColdCut coldTerrain() {
        return coldTerrain;
    }

    public CheckpointEntityPoi.Capture entitiesAndPoi() {
        return entitiesAndPoi;
    }

    public FixedCheckpointAux.Snapshot auxiliary() {
        return auxiliary;
    }

    public Timing timing() {
        return timing;
    }

    public void requireHealthy() throws IOException {
        coldTerrain.requireHealthy();
        entitiesAndPoi.requireHealthy();
    }

    void requirePublicationHealthy() throws IOException {
        coldTerrain.requireSessionHealthy();
        entitiesAndPoi.requireHealthy();
    }

    @Override
    public void close() {
        coldTerrain.close();
    }
}
