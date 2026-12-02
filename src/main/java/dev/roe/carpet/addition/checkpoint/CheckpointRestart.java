package dev.roe.carpet.addition.checkpoint;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.logging.LogUtils;
import dev.roe.carpet.addition.CarpetRoeSettings;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.storage.LevelResource;
import org.slf4j.Logger;

public final class CheckpointRestart {
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final int FORMAT = 1;
    private static final long SLOW_RECOVERY_AFTER = TimeUnit.SECONDS.toNanos(60);
    private static final long POLL_INTERVAL = TimeUnit.MILLISECONDS.toNanos(100);
    private static final long SLOW_POLL_INTERVAL = TimeUnit.SECONDS.toNanos(1);
    private static volatile CheckpointRestart current;

    private final MinecraftServer server;
    private final Path file;
    private CommandSourceStack requestedStop;
    private CompoundTag saved;
    private List<CheckpointLevelState.DimensionRestore> dimensions;
    private String failure;
    private String waitingFor = "";
    private long waitStartedAt;
    private long nextPoll;
    private boolean reportedSlowRecovery;
    private volatile boolean paused;
    private volatile boolean recovering;

    private CheckpointRestart(MinecraftServer server) {
        this.server = server;
        this.file = server.getWorldPath(LevelResource.ROOT).resolve("data").resolve("roe-restart-checkpoint.dat");
    }

    public static void register(CommandDispatcher<CommandSourceStack> dispatcher) {
        dispatcher.register(Commands.literal("checkpointRestart")
                .requires(source -> Commands.<CommandSourceStack>hasPermission(Commands.LEVEL_OWNERS).test(source)
                        && (CarpetRoeSettings.checkpointRestart || isRecovering(source.getServer())))
                .then(Commands.literal("stop").executes(context -> requestStop(context.getSource())))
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

    public static void beforeWorldLoad(MinecraftServer server) {
        CheckpointRestart job = new CheckpointRestart(server);
        current = job;
        if (!Files.exists(job.file)) {
            return;
        }
        job.recovering = true;
        job.paused = true;
        server.tickRateManager().setFrozen(true);
        try {
            job.saved = NbtIo.readCompressed(job.file, NbtAccounter.create(64L * 1024 * 1024));
            if (job.saved.getIntOr("format", -1) != FORMAT || job.saved.getList("levels").isEmpty()
                    || job.saved.getList("fake_players").isEmpty()) {
                throw new IOException("Unsupported restart checkpoint format");
            }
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

    private static int status(CommandSourceStack source) {
        CheckpointRestart job = current;
        String message;
        if (job == null || job.server != source.getServer()) {
            message = "No restart checkpoint is active.";
        } else if (job.failure != null) {
            message = "Checkpoint recovery paused: " + job.failure;
        } else if (job.recovering) {
            message = job.waitingFor.isEmpty() ? "Preparing checkpoint recovery."
                    : "Checkpoint recovery is waiting for " + job.waitingFor;
        } else {
            message = job.requestedStop == null ? "No restart checkpoint is active." : "Checkpoint stop is queued.";
        }
        source.sendSuccess(() -> Component.literal(message), false);
        return 1;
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
            Files.deleteIfExists(job.file);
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
            CompoundTag snapshot = new CompoundTag();
            snapshot.putInt("format", FORMAT);
            snapshot.put("levels", CheckpointLevelState.capture(server));
            ListTag actors = FakePlayerCheckpoint.capture(server);
            snapshot.put("fake_players", actors);
            if (!server.saveEverything(true, true, true)) {
                throw new IOException("The server did not save the world");
            }
            GcaResidencyCheckpoint.verifySavedResidents(server, actors);
            write(snapshot);
            LOGGER.info("Checkpoint saved; stopping the server");
            source.sendSuccess(() -> Component.literal("Checkpoint saved; stopping the server"), true);
            server.halt(false);
        } catch (IOException | RuntimeException exception) {
            LOGGER.error("Checkpoint stop failed", exception);
            paused = false;
            server.tickRateManager().setFrozen(alreadyFrozen);
            source.sendFailure(Component.literal("Checkpoint stop failed: " + exception.getMessage()));
        }
    }

    private void prepareRecovery() {
        try {
            dimensions = CheckpointLevelState.prepare(server, saved.getList("levels").orElseThrow());
            startWaiting();
            LOGGER.info("World simulation paused while restoring the restart checkpoint");
        } catch (RuntimeException exception) {
            failRecovery("Could not prepare the restart checkpoint", exception);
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
            List<String> missing = new ArrayList<>();
            for (CheckpointLevelState.DimensionRestore job : dimensions) {
                job.blockers(missing);
            }
            if (missing.isEmpty()) {
                ListTag bots = saved.getList("fake_players").orElseThrow();
                missing.addAll(FakePlayerCheckpoint.restore(server, bots));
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
                return;
            }

            for (CheckpointLevelState.DimensionRestore job : dimensions) {
                job.restore();
            }
            Files.delete(file);
            releaseSimulation();
            LOGGER.info("Checkpoint restored; resuming world simulation");
        } catch (IOException | RuntimeException exception) {
            failRecovery("Could not apply the restart checkpoint", exception);
        }
    }

    private void write(CompoundTag snapshot) throws IOException {
        Files.createDirectories(file.getParent());
        Path temporary = Files.createTempFile(file.getParent(), "restart-checkpoint-", ".tmp");
        try {
            NbtIo.writeCompressed(snapshot, temporary);
            Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private void releaseSimulation() {
        failure = null;
        waitingFor = "";
        saved = null;
        dimensions = null;
        recovering = false;
        paused = false;
        server.tickRateManager().setFrozen(false);
    }

    private void failRecovery(String message, Exception exception) {
        failure = message + ": " + exception.getMessage();
        LOGGER.error("{}; world remains paused", message, exception);
    }
}
