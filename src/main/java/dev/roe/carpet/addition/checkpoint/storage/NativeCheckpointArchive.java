package dev.roe.carpet.addition.checkpoint.storage;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;

/** Materializes a detached native cut over a private copy of the cold world baseline. */
public final class NativeCheckpointArchive {
    private NativeCheckpointArchive() {}

    public static OwnedMcaBarrier.Receipt write(FixedC2meNativeCut cut, Path stage, long deadline,
                                                BooleanSupplier eligible) throws Exception {
        requireEligible(deadline, eligible);
        cut.requireHealthy();
        long tick = cut.residentTerrain().tick();
        List<OwnedMcaBarrier.Pending> records = new ArrayList<>();
        for (var resident : cut.residentTerrain().residents()) {
            requireEligible(deadline, eligible);
            var slot = new OwnedMcaBarrier.Slot(resident.dimension(), OwnedMcaBarrier.Lane.TERRAIN, resident.position());
            records.add(resolved(slot, tick, resident.encode()));
        }
        for (var cold : cut.coldTerrain().slots()) {
            requireEligible(deadline, eligible);
            var slot = new OwnedMcaBarrier.Slot(cold.dimension(), OwnedMcaBarrier.Lane.TERRAIN, cold.position());
            var content = FixedC2meTerrain.awaitForArchive(cold.cut(), deadline);
            records.add(resolved(slot, tick, content));
        }
        for (var entry : cut.entitiesAndPoi().versions().entrySet()) {
            requireEligible(deadline, eligible);
            var key = entry.getKey();
            var lane = switch (key.lane()) {
                case ENTITIES -> OwnedMcaBarrier.Lane.ENTITIES;
                case POI -> OwnedMcaBarrier.Lane.POI;
            };
            var slot = new OwnedMcaBarrier.Slot(key.dimension(), lane, key.position());
            records.add(resolved(slot, tick, entry.getValue().copyPayload()));
        }

        cut.entitiesAndPoi().verifyPlayerOwnership(cut.auxiliary().activePlayerFiles());
        var receipt = OwnedMcaBarrier.writeAndVerify(stage, tick, records, deadline);
        requireEligible(deadline, eligible);
        cut.auxiliary().writeVerificationOverlay(stage, cut.entitiesAndPoi(),
                () -> eligible.getAsBoolean() && System.nanoTime() - deadline < 0);
        var level = NbtIo.readCompressed(stage.resolve("level.dat"), NbtAccounter.create(64L << 20));
        if (level.getCompoundOrEmpty("Data").getLongOr("Time", -1) != tick) {
            throw new IOException("A staged level.dat differs from the cut");
        }
        cut.requireHealthy();
        requireEligible(deadline, eligible);
        return receipt;
    }

    private static OwnedMcaBarrier.Pending resolved(OwnedMcaBarrier.Slot slot, long tick,
                                                    net.minecraft.nbt.CompoundTag payload) {
        return new OwnedMcaBarrier.Pending(slot, CompletableFuture.completedFuture(new OwnedMcaBarrier.Version(tick, payload)));
    }

    private static void requireEligible(long deadline, BooleanSupplier eligible) throws IOException, TimeoutException {
        if (!eligible.getAsBoolean()) {
            throw new InterruptedIOException("The checkpoint archive request was cancelled");
        }
        if (System.nanoTime() - deadline >= 0) {
            throw new TimeoutException("The checkpoint archive deadline expired");
        }
    }
}
