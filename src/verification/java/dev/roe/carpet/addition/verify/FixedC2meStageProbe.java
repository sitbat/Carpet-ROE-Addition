package dev.roe.carpet.addition.verify;

import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import dev.roe.carpet.addition.checkpoint.CheckpointRestart;
import dev.roe.carpet.addition.checkpoint.storage.FixedC2meActiveTerrain;
import dev.roe.carpet.addition.checkpoint.storage.FixedC2meNativeCut;
import dev.roe.carpet.addition.checkpoint.storage.NativeCheckpointArchive;
import dev.roe.carpet.addition.checkpoint.storage.NativeCutDeadline;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.server.MinecraftServer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class FixedC2meStageProbe {
    private static final Logger LOG = LoggerFactory.getLogger("ROE native world verification");
    private static Request requested;
    private static boolean writing;

    private FixedC2meStageProbe() {}

    private record Request(MinecraftServer server, String id, int limitMillis, int delayMillis,
                           boolean checkpoint, long target, long retryUntil) {}

    static LiteralArgumentBuilder<CommandSourceStack> command(String literal, boolean checkpoint) {
        return Commands.literal(literal)
                .then(Commands.argument("id", StringArgumentType.word())
                        .then(Commands.argument("millis", IntegerArgumentType.integer(1, 2000))
                                .then(Commands.argument("delay", IntegerArgumentType.integer(0, 2000))
                                        .executes(context -> queue(context, checkpoint, 0))
                                        .then(Commands.argument("tick", IntegerArgumentType.integer(1))
                                                .executes(context -> queue(context, checkpoint,
                                                        IntegerArgumentType.getInteger(context, "tick")))))));
    }

    private static int queue(com.mojang.brigadier.context.CommandContext<CommandSourceStack> context,
                             boolean checkpoint, long target) {
        String id = StringArgumentType.getString(context, "id");
        if (requested != null || writing || !id.matches("[a-z0-9][a-z0-9-]{0,40}")) {
            return 0;
        }
        requested = new Request(context.getSource().getServer(), id, IntegerArgumentType.getInteger(context, "millis"),
                IntegerArgumentType.getInteger(context, "delay"), checkpoint, target,
                System.nanoTime() + TimeUnit.SECONDS.toNanos(2));
        LOG.info("ROE_NATIVE_COMBINED queued id={} target={}", id, target);
        return 1;
    }

    static void boundary(MinecraftServer server) {
        Request current = requested;
        if (current == null || current.server != server) {
            return;
        }
        if (server.overworld().getGameTime() < current.target) {
            return;
        }
        requested = null;
        long started = System.nanoTime();
        long deadline = started + TimeUnit.MILLISECONDS.toNanos(current.limitMillis);
        FixedC2meNativeCut selected;
        UUID batch = current.checkpoint ? UUID.randomUUID() : null;
        CheckpointRestart.NativeBackupInputs inputs;
        FixedC2meVerificationFiles configurations;
        long checkpointNs;
        long configurationNs;
        try {
            long chunkEpoch = FixedC2meActiveTerrain.checkpointChunkEpoch();
            inputs = CheckpointRestart.captureNativeBackup(server, batch, deadline);
            long capturedCheckpoint = System.nanoTime();
            checkpointNs = capturedCheckpoint - started;
            configurations = FixedC2meVerificationFiles.capture(server, inputs.residents(), deadline);
            configurationNs = System.nanoTime() - capturedCheckpoint;
            NativeCutDeadline.require(deadline, "fixture configuration");
            selected = FixedC2meNativeCut.select(server, batch, inputs.checkpointActors(), chunkEpoch, deadline);
        } catch (Exception failure) {
            if (failure instanceof FixedC2meActiveTerrain.TransitionInProgress && current.target == 0
                    && System.nanoTime() - current.retryUntil < 0) {
                requested = current;
                return;
            }
            LOG.info("ROE_NATIVE_COMBINED reject id={} gt={} cut_ns={} reason={}", current.id,
                    server.overworld().getGameTime(), System.nanoTime() - started, failure.getMessage());
            return;
        }
        long elapsed = System.nanoTime() - started;
        writing = true;
        LOG.info("ROE_NATIVE_COMBINED sealed id={} gt={} cut_ns={} active={} cold={} other_slots={} aux={} configs={}",
                current.id, selected.residentTerrain().tick(), elapsed, selected.residentTerrain().residents().size(),
                selected.coldTerrain().slots().size(), selected.entitiesAndPoi().versions().size(),
                selected.auxiliary().fileCount(), configurations.present().size());
        var timing = selected.timing();
        LOG.info("ROE_NATIVE_COMBINED_TIMING id={} marker_ns={} mods_ns={} terrain_ns={} cold_ns={} aux_ns={} entities_poi_ns={}",
                current.id, checkpointNs, configurationNs, timing.residentTerrain(), timing.coldTerrain(),
                timing.auxiliary(), timing.entitiesAndPoi());
        Thread.ofVirtual().name("roe-native-stage-verification")
                .start(() -> write(current, selected, batch, inputs, configurations));
    }

    private static void write(Request request, FixedC2meNativeCut selected, UUID batch,
                              CheckpointRestart.NativeBackupInputs inputs,
                              FixedC2meVerificationFiles configurations) {
        long tick = selected.residentTerrain().tick();
        long started = System.nanoTime();
        try (selected) {
            TimeUnit.MILLISECONDS.sleep(request.delayMillis);
            Path stage = Path.of("roe-native-stage", request.id, "world");
            if (!Files.isDirectory(stage, LinkOption.NOFOLLOW_LINKS)
                    || !Files.isRegularFile(stage.resolve("level.dat"), LinkOption.NOFOLLOW_LINKS)
                    || Files.exists(stage.resolve("session.lock"), LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("A private cold baseline is required for the verification stage");
            }
            var receipt = NativeCheckpointArchive.write(selected, stage, started + TimeUnit.SECONDS.toNanos(30),
                    request.server::isRunning);
            configurations.write(stage);
            var level = NbtIo.readCompressed(stage.resolve("level.dat"), NbtAccounter.create(64L << 20));
            var data = level.getCompoundOrEmpty("Data");
            if (batch != null) {
                if (!batch.toString().equals(data.getStringOr("roe_checkpoint_save_batch", ""))) {
                    throw new IOException("A staged level.dat does not match the checkpoint batch");
                }
                Path sidecar = stage.resolve("data/roe-online-backup-checkpoint.dat");
                inputs.writeSidecar(sidecar, batch);
            }
            selected.requireHealthy();
            LOG.info("ROE_NATIVE_COMBINED staged id={} gt={} worker_ns={} records={} deleted={} forced_files={}",
                    request.id, tick, System.nanoTime() - started, receipt.records(), receipt.deletions(), receipt.forcedFiles());
        } catch (Exception failure) {
            LOG.warn("ROE_NATIVE_COMBINED stage_failed id=" + request.id, failure);
        } finally {
            request.server.execute(() -> writing = false);
        }
    }
}
