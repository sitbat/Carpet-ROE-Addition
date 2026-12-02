package dev.roe.carpet.addition.checkpoint;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.logging.LogUtils;
import dev.roe.carpet.addition.CarpetRoeSettings;
import dev.roe.carpet.addition.realplayer.RealPlayerSessions;
import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.zip.GZIPInputStream;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.storage.RegionStorageInfo;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.level.storage.WorldData;
import org.slf4j.Logger;

public final class CheckpointRestart {
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final int LEGACY_FORMAT = 1;
    private static final int UNBOUND_FORMAT = 2;
    private static final int FORMAT = 3;
    private static final long NBT_LIMIT = 64L * 1024 * 1024;
    // Version 1 accounts for a compound, field names and boxed numbers for each scheduled tick.
    private static final long LEGACY_NBT_LIMIT = 160L * 1024 * 1024;
    private static final long SLOW_RECOVERY_AFTER = TimeUnit.SECONDS.toNanos(60);
    private static final long POLL_INTERVAL = TimeUnit.MILLISECONDS.toNanos(100);
    private static final long SLOW_POLL_INTERVAL = TimeUnit.SECONDS.toNanos(1);
    private static volatile CheckpointRestart current;

    private final MinecraftServer server;
    private final Path file;
    private volatile CommandSourceStack requestedStop;
    private Snapshot saved;
    private ListTag fakePlayers;
    private List<CheckpointLevelState.DimensionRestore> dimensions;
    private UUID writingBatch;
    private volatile CheckpointSaveFailures saveFailures;
    private UUID recoveryBatch;
    private boolean checkpointCommitted;
    private boolean recoveryApplied;
    private String failure;
    private String waitingFor = "";
    private long waitStartedAt;
    private long nextPoll;
    private boolean reportedSlowRecovery;
    private volatile boolean paused;
    private volatile boolean recovering;

    private CheckpointRestart(MinecraftServer server) {
        this.server = server;
        this.file = checkpointPath(server.getWorldPath(LevelResource.ROOT));
    }

    public static void register(CommandDispatcher<CommandSourceStack> dispatcher) {
        dispatcher.register(Commands.literal("checkpointRestart")
                .requires(source -> Commands.<CommandSourceStack>hasPermission(Commands.LEVEL_OWNERS).test(source)
                        && (CarpetRoeSettings.checkpointRestart || isRecovering(source.getServer())
                        || isStopQueued(source.getServer())))
                .then(Commands.literal("stop").executes(context -> requestStop(context.getSource())))
                .then(Commands.literal("check").executes(context -> check(context.getSource())))
                .then(Commands.literal("status").executes(context -> status(context.getSource())))
                .then(Commands.literal("retry").executes(context -> retry(context.getSource())))
                .then(Commands.literal("cancel").executes(context -> cancel(context.getSource()))));
    }

    public static boolean isPaused(MinecraftServer server) {
        CheckpointRestart job = current;
        return job != null && job.server == server && job.paused;
    }

    public static boolean isRecovering(MinecraftServer server) {
        CheckpointRestart job = current;
        return job != null && job.server == server && job.recovering;
    }

    private static boolean isStopQueued(MinecraftServer server) {
        CheckpointRestart job = current;
        return job != null && job.server == server && job.requestedStop != null;
    }

    public static boolean isWorldSaveProtected(MinecraftServer server) {
        CheckpointRestart job = current;
        return job != null && job.server == server && (job.recovering || job.checkpointCommitted);
    }

    public static void writeSaveBatch(WorldData data, CompoundTag tag) {
        CheckpointRestart job = current;
        if (job != null && job.server.isSameThread() && job.writingBatch != null && job.server.getWorldData() == data) {
            tag.putString(CheckpointSaveBatch.LEVEL_TAG, job.writingBatch.toString());
        }
    }

    private static CheckpointSaveFailures activeSave(MinecraftServer server) {
        CheckpointRestart job = current;
        return job != null && job.server == server ? job.saveFailures : null;
    }

    private static CheckpointSaveFailures activeSave(Path path) {
        CheckpointRestart job = current;
        CheckpointSaveFailures active = job == null ? null : job.saveFailures;
        return active != null && active.owns(path) ? active : null;
    }

    public static boolean isSavingCheckpointData(Path directory) {
        return activeSave(directory) != null;
    }

    public static void reportSavedDataFailure(Path path, Throwable cause) {
        CheckpointSaveFailures active = activeSave(path);
        if (active != null) {
            active.savedDataFailed(path, cause);
        }
    }

    public static void reportRegionSaveFailure(Path directory, RegionStorageInfo storage, ChunkPos pos, Throwable cause) {
        CheckpointSaveFailures active = activeSave(directory);
        if (active != null) {
            active.regionFailed(storage, pos, cause);
        }
    }

    public static void reportChunkSaveFailure(MinecraftServer server, RegionStorageInfo storage, ChunkPos pos,
                                              Throwable cause) {
        CheckpointSaveFailures active = activeSave(server);
        if (active != null) {
            active.regionFailed(storage, pos, cause);
        }
    }

    public static void markCheckpointChunkForRetry(MinecraftServer server, ChunkAccess chunk) {
        CheckpointSaveFailures active = activeSave(server);
        if (active != null) {
            active.terrainSerializationFailed(chunk);
        }
    }

    public static void watchCheckpointChunkWrite(MinecraftServer server, RegionStorageInfo storage, ChunkAccess chunk,
                                                 CompletableFuture<Void> write) {
        CheckpointSaveFailures active = activeSave(server);
        if (active != null) {
            active.watchTerrainWrite(storage, chunk, write);
        }
    }

    private static Path checkpointPath(Path worldRoot) {
        return worldRoot.resolve("data").resolve("roe-restart-checkpoint.dat");
    }

    public static boolean hasCheckpointMarker(Path worldRoot) {
        return !Files.notExists(checkpointPath(worldRoot), LinkOption.NOFOLLOW_LINKS);
    }

    public static void beforeWorldLoad(MinecraftServer server) {
        CheckpointRestart job = new CheckpointRestart(server);
        current = job;
        if (Files.notExists(job.file, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        job.recovering = true;
        job.paused = true;
        server.tickRateManager().setFrozen(true);
        try {
            job.saved = read(job.file, true);
            LOGGER.info("Read restart checkpoint format {} ({} bytes of NBT accounting)",
                    job.saved.format(), job.saved.nbtUsage());
        } catch (IOException | RuntimeException exception) {
            job.failRecovery("Could not read the restart checkpoint", exception);
        }
    }

    public static void afterWorldLoad(MinecraftServer server) {
        CheckpointRestart job = current;
        if (job != null && job.server == server && job.recovering && job.failure == null) {
            job.prepareRecovery();
        }
    }

    public static void beforeTick(MinecraftServer server) {
        if (isPaused(server)) {
            server.tickRateManager().setFrozen(true);
            server.tickRateManager().setFrozenTicksToRun(0);
        }
    }

    public static void afterTick(MinecraftServer server) {
        CheckpointRestart job = current;
        if (job == null || job.server != server) {
            return;
        }
        if (job.requestedStop != null) {
            job.stopAtBoundary();
        } else if (job.recovering && job.failure == null) {
            job.pollRecovery();
        }
    }

    private static int requestStop(CommandSourceStack source) {
        CheckpointRestart job = current;
        if (!CarpetRoeSettings.checkpointRestart || job == null || job.server != source.getServer()
                || job.paused || job.requestedStop != null) {
            source.sendFailure(Component.literal("A checkpoint stop is not available."));
            return 0;
        }
        job.requestedStop = source;
        source.sendSuccess(() -> Component.literal("A checkpoint stop is queued for the end of this game tick."), true);
        return 1;
    }

    private static int check(CommandSourceStack source) {
        CheckpointRestart job = current;
        if (job == null || job.server != source.getServer()) {
            source.sendFailure(Component.literal("Checkpoint preflight is unavailable while the server is starting."));
            return 0;
        }
        if (job.recovering || job.requestedStop != null) {
            source.sendFailure(Component.literal("Checkpoint preflight is unavailable. " + job.statusMessage()));
            return 0;
        }
        if (!CarpetRoeSettings.checkpointRestart || job.paused) {
            source.sendFailure(Component.literal("Checkpoint preflight is unavailable."));
            return 0;
        }

        List<String> blockers = new ArrayList<>();
        FakePlayerCheckpoint.captureBlockers(job.server, blocker -> blockers.add(blocker.getMessage()));
        for (var level : job.server.getAllLevels()) {
            try {
                CheckpointRandomState.checkCanCapture(level.getRandom(), level.dimension().identifier().toString());
            } catch (IllegalStateException blocker) {
                blockers.add(blocker.getMessage());
            }
        }
        try {
            String occupied = job.markerPathBlocker();
            if (occupied != null) {
                blockers.add(occupied);
            }
        } catch (SecurityException exception) {
            blockers.add("Could not inspect the restart checkpoint path. Check access to the world's data directory.");
        }
        reportCapacity(source, blockers);
        if (blockers.isEmpty()) {
            source.sendSuccess(() -> Component.literal("Checkpoint preflight passed for current state. "
                    + "Checkpoint stop still verifies the saved files."), false);
            return 1;
        }
        source.sendFailure(Component.literal("Checkpoint preflight found " + blockers.size() + " blocking condition(s)."));
        for (String blocker : blockers) {
            source.sendFailure(Component.literal(blocker));
        }
        return 0;
    }

    private static void reportCapacity(CommandSourceStack source, List<String> blockers) {
        CheckpointScheduledTicks.Estimate estimate;
        try {
            estimate = CheckpointScheduledTicks.estimate(source.getServer());
        } catch (RuntimeException exception) {
            LOGGER.warn("Could not inspect scheduled ticks during checkpoint preflight", exception);
            blockers.add("Could not inspect the scheduled tick queues. Check the server log.");
            return;
        }
        long minimumBytes = estimate.minimumBytes();
        source.sendSuccess(() -> Component.literal("Scheduled ticks in checkpoint scope: %d block, %d fluid. "
                .formatted(estimate.blocks(), estimate.fluids())
                + "At least " + minimumBytes + " bytes of the " + NBT_LIMIT
                + " byte NBT read budget for packed rows alone."), false);
        if (minimumBytes > NBT_LIMIT) {
            blockers.add("Scheduled ticks exceed the restart checkpoint read budget. "
                    + "Let pending ticks run and check again before stopping.");
        }
    }

    private static int status(CommandSourceStack source) {
        CheckpointRestart job = current;
        String message = job == null || job.server != source.getServer()
                ? "No restart checkpoint is active." : job.statusMessage();
        source.sendSuccess(() -> Component.literal(message), false);
        return 1;
    }

    private String statusMessage() {
        if (failure != null) {
            return "Checkpoint recovery paused: " + failure;
        }
        if (recovering) {
            return waitingFor.isEmpty() ? "Preparing checkpoint recovery."
                    : "Checkpoint recovery is waiting for " + waitingFor;
        }
        return requestedStop == null ? "No restart checkpoint is active." : "Checkpoint stop is queued.";
    }

    private static int retry(CommandSourceStack source) {
        CheckpointRestart job = current;
        if (job == null || job.server != source.getServer() || !job.recovering || job.dimensions == null) {
            source.sendFailure(Component.literal("There is no prepared checkpoint recovery to retry."));
            return 0;
        }
        job.failure = null;
        job.startWaiting();
        source.sendSuccess(() -> Component.literal("Retrying checkpoint recovery."), true);
        return 1;
    }

    private static int cancel(CommandSourceStack source) {
        CheckpointRestart job = current;
        if (job == null || job.server != source.getServer() || !job.recovering) {
            source.sendFailure(Component.literal("No checkpoint recovery is active."));
            return 0;
        }
        try {
            if (job.recoveryBatch == null) {
                Files.deleteIfExists(job.file);
            } else {
                CheckpointSaveBatch.verifyOnDisk(job.server, job.recoveryBatch);
                CheckpointSaveBatch.consume(job.file, job.recoveryBatch);
            }
            if (job.dimensions != null) {
                job.dimensions.forEach(CheckpointLevelState.DimensionRestore::removeTickets);
            }
            job.releaseSimulation();
        } catch (IOException | RuntimeException exception) {
            job.failRecovery("Could not cancel checkpoint recovery", exception);
            return 0;
        }
        source.sendSuccess(() -> Component.literal("Discarded the restart checkpoint and resumed the world."), true);
        return 1;
    }

    private void stopAtBoundary() {
        CommandSourceStack source = requestedStop;
        requestedStop = null;
        boolean alreadyFrozen = server.tickRateManager().isFrozen();
        try {
            FakePlayerCheckpoint.checkCanCapture(server);
            paused = true;
            server.tickRateManager().setFrozen(true);
            saveCheckpoint();
        } catch (IOException | RuntimeException exception) {
            LOGGER.error("Checkpoint stop failed", exception);
            paused = false;
            server.tickRateManager().setFrozen(alreadyFrozen);
            source.sendFailure(Component.literal("Checkpoint stop failed: " + exception.getMessage()));
            return;
        }
        LOGGER.info("Checkpoint saved; stopping the server");
        try {
            source.sendSuccess(() -> Component.literal("Checkpoint saved; stopping the server"), true);
        } finally {
            server.halt(false);
        }
    }

    private void prepareRecovery() {
        try {
            UUID batch = saved.saveBatch();
            CheckpointSaveBatch.verifyLoaded(server, file, batch);
            dimensions = CheckpointLevelState.prepare(server, saved.levels(), saved.format() == LEGACY_FORMAT);
            recoveryBatch = batch;
            fakePlayers = saved.fakePlayers();
            startWaiting();
            LOGGER.info("World simulation paused while restoring the restart checkpoint");
        } catch (IOException | RuntimeException exception) {
            failRecovery("Could not prepare the restart checkpoint", exception);
        } finally {
            saved = null;
        }
    }

    private void startWaiting() {
        waitStartedAt = System.nanoTime();
        nextPoll = waitStartedAt;
        reportedSlowRecovery = false;
    }

    private void pollRecovery() {
        long now = System.nanoTime();
        if (dimensions == null || now - nextPoll < 0) {
            return;
        }
        nextPoll = now + (reportedSlowRecovery ? SLOW_POLL_INTERVAL : POLL_INTERVAL);
        try {
            if (!recoveryApplied) {
                if (!restoreWhenReady(now)) {
                    return;
                }
                recoveryApplied = true;
            } else if (recoveryBatch != null) {
                CheckpointSaveBatch.verifyOnDisk(server, recoveryBatch);
            }
            if (recoveryBatch == null) {
                Files.delete(file);
            } else {
                CheckpointSaveBatch.consume(file, recoveryBatch);
            }
            releaseSimulation();
            LOGGER.info("Checkpoint restored; resuming world simulation");
        } catch (IOException | RuntimeException exception) {
            failRecovery("Could not apply the restart checkpoint", exception);
        }
    }

    private boolean restoreWhenReady(long now) throws IOException {
        List<String> missing = new ArrayList<>();
        for (CheckpointLevelState.DimensionRestore job : dimensions) {
            job.blockers(missing);
        }
        if (missing.isEmpty()) {
            if (recoveryBatch != null) {
                CheckpointSaveBatch.verifyOnDisk(server, recoveryBatch);
            }
            missing.addAll(FakePlayerCheckpoint.restore(server, fakePlayers));
        }
        if (!missing.isEmpty()) {
            waitingFor = String.join(", ", missing.stream().limit(8).toList());
            if (missing.size() > 8) {
                waitingFor += " and " + (missing.size() - 8) + " more";
            }
            if (!reportedSlowRecovery && now - waitStartedAt >= SLOW_RECOVERY_AFTER) {
                reportedSlowRecovery = true;
                nextPoll = now + SLOW_POLL_INTERVAL;
                LOGGER.warn("Checkpoint recovery is still waiting for {} after 60 seconds; continuing automatic checks while paused",
                        waitingFor);
            }
            return false;
        }
        for (CheckpointLevelState.DimensionRestore job : dimensions) {
            job.restore();
        }
        return true;
    }

    private void saveCheckpoint() throws IOException {
        requireFreeMarkerPath();
        Files.createDirectories(file.getParent());
        UUID batch = UUID.randomUUID();
        Path temporary = Files.createTempFile(file.getParent(), "restart-checkpoint-", ".tmp");
        try {
            writeSnapshot(temporary, batch);
            ListTag actors = verifySnapshot(temporary, batch);
            RealPlayerSessions.protectBeforeCheckpointStop(server);
            saveWorld(batch);
            GcaResidencyCheckpoint.verifySavedResidents(server, actors);
            RealPlayerSessions.protectBeforeCheckpointStop(server);
            requireFreeMarkerPath();
            Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE);
            checkpointCommitted = true;
        } catch (IOException | RuntimeException exception) {
            try {
                Files.deleteIfExists(temporary);
            } catch (IOException cleanup) {
                exception.addSuppressed(cleanup);
            }
            throw exception;
        }
    }

    private void requireFreeMarkerPath() throws IOException {
        String blocker = markerPathBlocker();
        if (blocker != null) {
            throw new IOException(blocker);
        }
    }

    private String markerPathBlocker() {
        if (Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
            return "The restart checkpoint path already exists: " + file;
        }
        Path parent = file.getParent();
        if (Files.exists(parent, LinkOption.NOFOLLOW_LINKS) && !Files.isDirectory(parent)) {
            return "The restart checkpoint parent path is not a directory: " + parent;
        }
        if (!Files.notExists(file, LinkOption.NOFOLLOW_LINKS)) {
            return "Could not inspect the restart checkpoint path. Check access to the world's data directory.";
        }
        return null;
    }

    private void saveWorld(UUID batch) throws IOException {
        var failures = new CheckpointSaveFailures(server);
        writingBatch = batch;
        saveFailures = failures;
        try {
            boolean saved;
            try {
                saved = server.saveEverything(true, true, true);
            } catch (RuntimeException exception) {
                failures.verify();
                throw exception;
            }
            failures.verify();
            if (!saved) {
                throw new IOException("The server did not save the world");
            }
        } finally {
            saveFailures = null;
            writingBatch = null;
        }
        // Vanilla can log level.dat I/O errors without failing saveEverything.
        CheckpointSaveBatch.verifySaved(server, batch);
    }

    private void writeSnapshot(Path temporary, UUID batch) throws IOException {
        CompoundTag snapshot = new CompoundTag();
        snapshot.putInt("format", FORMAT);
        snapshot.putString(CheckpointSaveBatch.MARKER_TAG, batch.toString());
        snapshot.put("levels", CheckpointLevelState.capture(server, NBT_LIMIT));
        snapshot.put("fake_players", FakePlayerCheckpoint.capture(server));
        NbtIo.writeCompressed(snapshot, temporary);
        try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.WRITE)) {
            channel.force(true);
        }
    }

    private static ListTag verifySnapshot(Path temporary, UUID expectedBatch) throws IOException {
        try {
            Snapshot snapshot = read(temporary, false);
            if (!expectedBatch.equals(snapshot.saveBatch())) {
                throw new IOException("Written restart checkpoint save batch differs");
            }
            CheckpointLevelState.validateScheduledTicks(snapshot.levels());
            LOGGER.info("Verified restart checkpoint format {} ({} bytes of NBT accounting)",
                    snapshot.format(), snapshot.nbtUsage());
            return snapshot.fakePlayers();
        } catch (IOException | RuntimeException exception) {
            throw new IOException("The written restart checkpoint could not be read back: " + exception.getMessage(), exception);
        }
    }

    private static Snapshot read(Path path, boolean allowLegacy) throws IOException {
        NbtAccounter budget = NbtAccounter.create(allowLegacy ? LEGACY_NBT_LIMIT : NBT_LIMIT);
        CompoundTag root;
        try (var bytes = Files.newInputStream(path);
             var gzip = new GZIPInputStream(bytes);
             var input = new DataInputStream(new BufferedInputStream(gzip))) {
            root = NbtIo.read(input, budget);
            // NBT ends before the gzip trailer. Reading to EOF verifies the trailer as well.
            if (input.read() != -1) {
                throw new IOException("Unexpected data after the restart checkpoint");
            }
        }
        int format = root.get("format") instanceof IntTag version ? version.value() : -1;
        if (format != FORMAT && !(allowLegacy && (format == LEGACY_FORMAT || format == UNBOUND_FORMAT))) {
            throw new IOException("Unsupported restart checkpoint format " + format);
        }
        if (format != LEGACY_FORMAT && budget.getUsage() > NBT_LIMIT) {
            throw new IOException("Restart checkpoint NBT exceeds the " + NBT_LIMIT + " byte budget");
        }
        ListTag levels = root.getList("levels").orElseThrow(() -> new IOException("Missing restart checkpoint dimensions"));
        ListTag actors = root.getList("fake_players").orElseThrow(() -> new IOException("Missing restart checkpoint fake players"));
        if (levels.isEmpty()) {
            throw new IOException("Missing restart checkpoint dimensions");
        }
        UUID batch = format == FORMAT ? CheckpointSaveBatch.readMarkerBatch(root) : null;
        return new Snapshot(format, batch, levels, actors, budget.getUsage());
    }

    private void releaseSimulation() {
        failure = null;
        waitingFor = "";
        saved = null;
        fakePlayers = null;
        dimensions = null;
        recoveryBatch = null;
        recoveryApplied = false;
        recovering = false;
        paused = false;
        server.tickRateManager().setFrozen(false);
    }

    private void failRecovery(String message, Exception exception) {
        failure = message + ": " + exception.getMessage();
        LOGGER.error("{}; world remains paused", message, exception);
    }

    private record Snapshot(int format, UUID saveBatch, ListTag levels, ListTag fakePlayers, long nbtUsage) {}
}
