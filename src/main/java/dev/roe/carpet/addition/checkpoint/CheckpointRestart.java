package dev.roe.carpet.addition.checkpoint;

import com.google.gson.JsonObject;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.logging.LogUtils;
import dev.roe.carpet.addition.CarpetRoeSettings;
import dev.roe.carpet.addition.command.RoeCommandFeedback;
import dev.roe.carpet.addition.checkpoint.storage.CarpetWorldFiles;
import dev.roe.carpet.addition.checkpoint.storage.FixedFzsdScore;
import dev.roe.carpet.addition.checkpoint.storage.NativeBackupTransport;
import dev.roe.carpet.addition.checkpoint.storage.NativeCutDeadline;
import dev.roe.carpet.addition.mixin.CheckpointPoiStorageAccess;
import dev.roe.carpet.addition.mixin.RoeCommandSourceAccess;
import dev.roe.carpet.addition.realplayer.RealPlayerSessions;
import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;
import net.minecraft.core.UUIDUtil;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.storage.RegionStorageInfo;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.level.storage.WorldData;
import net.minecraft.world.phys.Vec3;
import org.slf4j.Logger;

public final class CheckpointRestart {
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final Pattern MCDR_REQUEST_ID = Pattern.compile("[0-9a-f]{32}");
    private static final int MCDR_RECEIPT_JSON_LIMIT = 2048;
    private static final int LEGACY_FORMAT = 1;
    private static final int UNBOUND_FORMAT = 2;
    private static final int BOUND_FORMAT = 3;
    private static final int FZSD_SCORE_FORMAT = 4;
    private static final String FZSD_SCORE_STATE = "fzsd_score";
    private static final long MEBIBYTE = 1024L * 1024;
    private static final long NBT_LIMIT = 64 * MEBIBYTE;
    // Version 1 accounts for a compound, field names and boxed numbers for each scheduled tick.
    private static final long LEGACY_NBT_LIMIT = 160L * 1024 * 1024;
    private static final long SLOW_RECOVERY_AFTER = TimeUnit.SECONDS.toNanos(60);
    private static final long POLL_INTERVAL = TimeUnit.MILLISECONDS.toNanos(100);
    private static final long SLOW_POLL_INTERVAL = TimeUnit.SECONDS.toNanos(1);
    private static volatile CheckpointRestart current;

    private final MinecraftServer server;
    private final Path file;
    private volatile StopRequest requestedStop;
    private OnlineCheckpointStage.Request requestedBackup;
    private NativeBackupTransport nativeBackup;
    private Snapshot saved;
    private volatile CompoundTag fzsdScoreState;
    private volatile boolean unreadableRecovery;
    private ListTag fakePlayers;
    private final HashSet<UUID> claimedGcaResidents = new HashSet<>();
    private List<CheckpointLevelState.DimensionRestore> dimensions;
    private UUID writingBatch;
    private volatile CheckpointSaveFailures saveFailures;
    private UUID recoveryBatch;
    private boolean checkpointCommitted;
    private boolean recoveryApplied;
    private RecoveryFailure failure;
    private RecoveryWaiting waitingFor;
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
                .requires(Commands.hasPermission(Commands.LEVEL_OWNERS))
                .then(Commands.literal("stop").requires(CheckpointRestart::hasCheckpointCommands)
                        .executes(context -> requestStop(context.getSource(), null)))
                .then(Commands.literal("check").requires(CheckpointRestart::hasCheckpointCommands)
                        .executes(context -> check(context.getSource())))
                .then(Commands.literal("status").requires(CheckpointRestart::hasCheckpointCommands)
                        .executes(context -> status(context.getSource())))
                .then(Commands.literal("retry").requires(CheckpointRestart::hasCheckpointCommands)
                        .executes(context -> retry(context.getSource())))
                .then(Commands.literal("cancel").requires(CheckpointRestart::hasCheckpointCommands)
                        .executes(context -> cancel(context.getSource())))
                .then(Commands.literal("vanillaStop").executes(context -> vanillaStop(context.getSource())))
                .then(Commands.literal("mcdrStop").requires(CheckpointRestart::isDedicatedConsole)
                        .then(Commands.argument("requestId", StringArgumentType.word())
                                .executes(context -> managedStop(context.getSource(),
                                        StringArgumentType.getString(context, "requestId")))))
                .then(Commands.literal("mcdrProbe").requires(CheckpointRestart::isDedicatedConsole)
                        .then(Commands.argument("requestId", StringArgumentType.word())
                                .executes(context -> managedProbe(context.getSource(),
                                        StringArgumentType.getString(context, "requestId"))))));
        OnlineCheckpointStage.register(dispatcher, CheckpointRestart::isDedicatedConsole);
    }

    private static boolean hasCheckpointCommands(CommandSourceStack source) {
        MinecraftServer server = source.getServer();
        return CarpetRoeSettings.checkpointRestart || isRecovering(server) || isStopQueued(server);
    }

    private static boolean isDedicatedConsole(CommandSourceStack source) {
        return source.getServer().isDedicatedServer()
                && ((RoeCommandSourceAccess) source).roe$feedbackSource() == source.getServer();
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
        job.nativeBackup = NativeBackupHost.create(server);
        current = job;
        if (Files.notExists(job.file, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        job.recovering = true;
        job.paused = true;
        server.tickRateManager().setFrozen(true);
        try {
            job.saved = read(job.file, true);
            job.fzsdScoreState = job.saved.fzsdScore();
            LOGGER.info("Read restart checkpoint format {} ({} bytes of NBT accounting)",
                    job.saved.format(), job.saved.nbtUsage());
        } catch (IOException | RuntimeException exception) {
            job.unreadableRecovery = true;
            job.failRecovery("Could not read the restart checkpoint",
                    "无法读取检查点。请检查文件及服务端日志。路径 " + job.file, exception);
        }
        if (job.fzsdScoreState != null && !CarpetWorldFiles.supportedJar()) {
            throw new IllegalStateException("This fzsd_score checkpoint requires the verified Carpet 26.3 server JAR");
        }
    }

    public static boolean isRestoringFzsdScore(MinecraftServer server) {
        CheckpointRestart job = current;
        return job != null && job.server == server && job.recovering
                && (job.fzsdScoreState != null || job.unreadableRecovery);
    }

    public static void afterWorldLoad(MinecraftServer server) {
        CheckpointRestart job = current;
        if (job != null && job.server == server && job.recovering && job.failure == null && job.saved != null) {
            job.prepareRecovery();
        }
    }

    /** Only the native GCA resident call at the end of loadLevel may claim this profile. */
    public static UUID claimOfflineGcaResident(MinecraftServer server, String name, String dimension,
                                                Vec3 position, GameType mode) {
        CheckpointRestart job = current;
        if (job == null || job.server != server || !job.recovering || !server.isSameThread()) {
            return null;
        }
        // The GCA resident callback and our normal preparation share the loadLevel RETURN boundary.
        afterWorldLoad(server);
        if (job.failure != null || job.recoveryBatch == null || job.fakePlayers == null) {
            return null;
        }
        CompoundTag match = null;
        for (Tag tag : job.fakePlayers) {
            if (tag instanceof CompoundTag actor && name.equalsIgnoreCase(actor.getStringOr("name", ""))) {
                if (match != null || !name.equals(actor.getStringOr("name", ""))) {
                    throw new IllegalStateException("The checkpoint resident name is ambiguous: " + name);
                }
                match = actor;
            }
        }
        if (match == null) {
            return null;
        }
        UUID recorded = match.read("uuid", UUIDUtil.CODEC).orElseThrow();
        if (!UUIDUtil.createOfflinePlayerUUID(name).equals(recorded)
                && !UUIDUtil.createOfflinePlayerUUID(name.toLowerCase(Locale.ROOT)).equals(recorded)) {
            return null;
        }
        Vec3 recordedPosition = new Vec3(match.getDouble("x").orElseThrow(), match.getDouble("y").orElseThrow(),
                match.getDouble("z").orElseThrow());
        if (!dimension.equals(match.getStringOr("dimension", "")) || !mode.name().equals(match.getStringOr("game_mode", ""))
                || position == null || !(position.distanceToSqr(recordedPosition) < 1.0E-10)) {
            throw new IllegalStateException("The saved GCA resident does not match the checkpoint: " + name);
        }
        if (server.getPlayerList().getPlayer(recorded) != null || server.getPlayerList().getPlayerByName(name) != null
                || RealPlayerSessions.hasPendingRecovery(server, recorded)) {
            throw new IllegalStateException("The GCA resident profile is already in use: " + name);
        }
        Path player = server.getWorldPath(LevelResource.PLAYER_DATA_DIR).resolve(recorded + ".dat");
        if (!Files.isRegularFile(player, LinkOption.NOFOLLOW_LINKS) || !job.claimedGcaResidents.add(recorded)) {
            throw new IllegalStateException("Cannot claim the matching GCA resident player data: " + name);
        }
        return recorded;
    }

    public static void beforeTick(MinecraftServer server) {
        if (isPaused(server)) {
            server.tickRateManager().setFrozen(true);
            server.tickRateManager().setFrozenTicksToRun(0);
        }
    }

    public static void afterTick(MinecraftServer server) {
        CheckpointRestart job = current;
        if (job == null || job.server != server || !server.isRunning()) {
            return;
        }
        if (job.requestedStop != null) {
            job.stopAtBoundary();
        } else if (job.recovering && job.failure == null) {
            job.pollRecovery();
        } else if (job.requestedBackup != null) {
            job.backupAtBoundary();
        } else if (job.nativeBackup != null) {
            job.nativeBackup.boundary();
        }
    }

    static NativeBackupTransport nativeBackup(MinecraftServer server) {
        var job = current;
        return job != null && job.server == server ? job.nativeBackup : null;
    }

    public static void closeNativeBackup(MinecraftServer server) {
        var transport = nativeBackup(server);
        if (transport != null) {
            transport.close();
        }
    }

    static boolean checkpointBackupEnabled() {
        return CarpetRoeSettings.checkpointBackup && CarpetRoeSettings.checkpointRestart;
    }

    static boolean requestOnlineBackup(MinecraftServer server, OnlineCheckpointStage.Request request) {
        CheckpointRestart job = current;
        if (job == null || job.server != server || !server.isRunning()
                || (request.mode() == OnlineCheckpointStage.Mode.CHECKPOINT && !checkpointBackupEnabled())
                || job.paused || job.requestedStop != null || job.requestedBackup != null) {
            return false;
        }
        job.requestedBackup = request;
        return true;
    }

    /** Returns null when the vanilla StopCommand should execute without changes. */
    public static Integer interceptVanillaStop(CommandSourceStack source) {
        return routeStop(source, null);
    }

    private static int managedStop(CommandSourceStack source, String requestId) {
        return isValidManagedRequest(source, requestId) ? routeStop(source, requestId) : 0;
    }

    private static int managedProbe(CommandSourceStack source, String requestId) {
        if (!isValidManagedRequest(source, requestId)) {
            return 0;
        }
        stopReceipt(requestId, "ready", "Checkpoint stop protocol is ready.");
        return 1;
    }

    private static boolean isValidManagedRequest(CommandSourceStack source, String requestId) {
        if (!MCDR_REQUEST_ID.matcher(requestId).matches()) {
            source.sendFailure(Component.literal("Invalid MCDR checkpoint request ID."));
            return false;
        }
        return true;
    }

    private static Integer routeStop(CommandSourceStack source, String requestId) {
        MinecraftServer server = source.getServer();
        if (isStopQueued(server)) {
            return rejectStop(source, requestId, "A checkpoint stop is already queued.", "已排队停服，请等待检查点写入结果。");
        }
        if (requestId != null && !server.isRunning()) {
            return rejectStop(source, requestId, "The server has already entered shutdown.", "服务器已进入停服流程。");
        }
        boolean recovering = isRecovering(server);
        if (!CarpetRoeSettings.checkpointReplaceStop || recovering) {
            if (requestId == null) {
                return null;
            }
            stopReceipt(requestId, "vanilla", recovering ? "Stopping while preserving the checkpoint under recovery."
                    : "The checkpointReplaceStop rule is disabled.");
            return runVanillaStop(source);
        }
        if (!CarpetRoeSettings.checkpointRestart) {
            return rejectStop(source, requestId,
                    "Checkpoint stop refused because checkpointRestart is disabled. Enable it or use checkpointRestart vanillaStop.",
                    "检查点重启规则未开启，已拒绝停服。请开启规则，或运行 /checkpointRestart vanillaStop。");
        }
        return requestStop(source, requestId);
    }

    private static int vanillaStop(CommandSourceStack source) {
        if (isStopQueued(source.getServer())) {
            return rejectStop(source, null, "A checkpoint stop is already queued.", "已排队停服，请等待检查点写入结果。");
        }
        return runVanillaStop(source);
    }

    private static int runVanillaStop(CommandSourceStack source) {
        try {
            source.sendSuccess(() -> Component.translatable("commands.stop.stopping"), true);
        } finally {
            source.getServer().halt(false);
        }
        return 1;
    }

    private static int rejectStop(CommandSourceStack source, String requestId, String reason, String inGame) {
        stopReceipt(requestId, "rejected", reason);
        source.sendFailure(Component.literal(RoeCommandFeedback.isPlayer(source) ? inGame : reason));
        return 0;
    }

    private static void stopReceipt(String requestId, String status, String reason) {
        if (requestId != null) {
            JsonObject response = new JsonObject();
            response.addProperty("id", requestId);
            response.addProperty("status", status);
            response.addProperty("reason", reason);
            String payload = response.toString();
            if (payload.length() > MCDR_RECEIPT_JSON_LIMIT) {
                // Even if every excerpt character needs a six-character JSON escape, the receipt fits.
                int end = Math.min(256, reason.length());
                if (Character.isHighSurrogate(reason.charAt(end - 1))) {
                    end--;
                }
                response.addProperty("reason", reason.substring(0, end) + "… See the Minecraft server log.");
                payload = response.toString();
            }
            LOGGER.info("CARPET_ROE_CHECKPOINT_MCDR_V1 {}", payload);
        }
    }

    private static int requestStop(CommandSourceStack source, String requestId) {
        CheckpointRestart job = current;
        if (!CarpetRoeSettings.checkpointRestart || job == null || job.server != source.getServer()
                || job.paused || job.requestedStop != null || job.requestedBackup != null || !job.server.isRunning()) {
            String reason = requestId != null && (job == null || job.server != source.getServer())
                    ? "Checkpoint stop is unavailable while the server is starting."
                    : "A checkpoint stop is not available.";
            return rejectStop(source, requestId, reason, stopUnavailableInGame(source, job));
        }
        job.requestedStop = new StopRequest(source, requestId);
        RoeCommandFeedback.success(source, "A checkpoint stop is queued for the end of this game tick.",
                Component.literal("已排队停服，将在本游戏刻结束后写入检查点。"), true);
        return 1;
    }

    private static String stopUnavailableInGame(CommandSourceStack source, CheckpointRestart job) {
        if (job == null || job.server != source.getServer()) {
            return "服务器正在启动，暂不能安排检查点停服。";
        }
        if (job.recovering) {
            return job.failure == null ? "正在恢复检查点，暂不能安排停服。请在控制台运行 checkpointRestart status。"
                    : "检查点恢复失败，暂不能安排停服。请在控制台运行 checkpointRestart status。";
        }
        if (job.requestedStop != null) {
            return "已排队停服，请等待检查点写入结果。";
        }
        return job.paused ? "正在写入检查点，请等待停服结果。"
                : "检查点重启规则未开启。请先开启规则再试。";
    }

    private static int check(CommandSourceStack source) {
        CheckpointRestart job = current;
        boolean inGame = RoeCommandFeedback.isPlayer(source);
        if (job == null || job.server != source.getServer()) {
            source.sendFailure(Component.literal(inGame ? "服务器正在启动，暂不能预检。"
                    : "Checkpoint preflight is unavailable while the server is starting."));
            return 0;
        }
        if (job.recovering || job.requestedStop != null) {
            source.sendFailure(Component.literal(inGame ? job.preflightUnavailableInGame()
                    : "Checkpoint preflight is unavailable. " + job.statusMessage()));
            return 0;
        }
        if (!CarpetRoeSettings.checkpointRestart || job.paused) {
            String message = "Checkpoint preflight is unavailable.";
            if (inGame) {
                message = job.paused ? "世界已暂停，暂不能预检。" : "检查点重启规则未开启，暂不能预检。";
            }
            source.sendFailure(Component.literal(message));
            return 0;
        }

        List<IllegalStateException> blockers = new ArrayList<>();
        FakePlayerCheckpoint.captureBlockers(job.server, blockers::add);
        for (var level : job.server.getAllLevels()) {
            try {
                CheckpointRandomState.checkCanCapture(level.getRandom(), level.dimension().identifier().toString());
            } catch (IllegalStateException blocker) {
                blockers.add(blocker);
            }
        }
        try {
            CheckpointBlocker markerBlocker = job.markerPathBlocker();
            if (markerBlocker != null) {
                blockers.add(markerBlocker);
            }
        } catch (SecurityException exception) {
            blockers.add(job.markerPathInaccessible());
        }
        var estimate = checkCapacity(job.server, blockers);
        if (!inGame && estimate != null) {
            reportCapacity(source, estimate);
        }
        if (blockers.isEmpty()) {
            if (inGame) {
                source.sendSuccess(() -> Component.literal("检查点预检通过").withStyle(ChatFormatting.GREEN)
                        .withStyle(style -> style.withHoverEvent(new HoverEvent.ShowText(
                                Component.literal("只检查当前状态，正式停服仍会验证存档。")))), false);
                source.sendSuccess(() -> Component.literal("待执行更新  方块 %d 项 · 流体 %d 项"
                        .formatted(estimate.blocks(), estimate.fluids())), false);
            } else {
                source.sendSuccess(() -> Component.literal("Checkpoint preflight passed for current state. "
                        + "Checkpoint stop still verifies the saved files."), false);
            }
            return 1;
        }
        source.sendFailure(Component.literal(inGame ? "检查点预检未通过（" + blockers.size() + " 项）"
                : "Checkpoint preflight found " + blockers.size() + " blocking condition(s)."));
        for (IllegalStateException blocker : blockers) {
            source.sendFailure(Component.literal(inGame ? blockerInGame(blocker) : blocker.getMessage()));
        }
        return 0;
    }

    private String preflightUnavailableInGame() {
        if (failure != null) {
            return "检查点恢复出错。请查看服务端日志。";
        }
        if (recovering) {
            return waitingFor == null ? "正在准备恢复检查点，暂不能预检。"
                    : "正在等待检查点恢复。请在控制台运行 checkpointRestart status。";
        }
        return "已排队停服，暂不能预检。";
    }

    private static String blockerInGame(IllegalStateException blocker) {
        if (blocker instanceof CheckpointBlocker known) {
            return known.chatMessage();
        }
        LOGGER.warn("Could not finish a checkpoint preflight check", blocker);
        return "有一项检查无法完成。请查看服务端日志。";
    }

    private static CheckpointScheduledTicks.Estimate checkCapacity(MinecraftServer server,
                                                                   List<IllegalStateException> blockers) {
        CheckpointScheduledTicks.Estimate estimate;
        try {
            estimate = CheckpointScheduledTicks.estimate(server);
        } catch (RuntimeException exception) {
            LOGGER.warn("Could not inspect scheduled ticks during checkpoint preflight", exception);
            blockers.add(new CheckpointBlocker("Could not inspect the scheduled tick queues. Check the server log.",
                    "无法统计待执行更新。请查看服务端日志。"));
            return null;
        }
        long minimumBytes = estimate.minimumBytes();
        if (minimumBytes > NBT_LIMIT) {
            long limitMiB = NBT_LIMIT / MEBIBYTE;
            String usage = minimumBytes - NBT_LIMIT < MEBIBYTE / 100
                    ? "下限略超 " + limitMiB + " MiB"
                    : String.format(Locale.ROOT, "下限约 %.2f MiB / %d MiB", minimumBytes / (double) MEBIBYTE, limitMiB);
            blockers.add(new CheckpointBlocker("Scheduled ticks exceed the restart checkpoint read budget. "
                    + "Let pending ticks run and check again before stopping.",
                    "待执行更新已超限（" + usage + "）。等部分更新执行后重查。"));
        }
        return estimate;
    }

    private static void reportCapacity(CommandSourceStack source, CheckpointScheduledTicks.Estimate estimate) {
        source.sendSuccess(() -> Component.literal("Scheduled ticks in checkpoint scope: %d block, %d fluid. "
                .formatted(estimate.blocks(), estimate.fluids())
                + "At least " + estimate.minimumBytes() + " bytes of the " + NBT_LIMIT
                + " byte NBT read budget for packed rows alone."), false);
    }

    private static int status(CommandSourceStack source) {
        CheckpointRestart job = current;
        boolean active = job != null && job.server == source.getServer();
        if (!RoeCommandFeedback.isPlayer(source)) {
            source.sendSuccess(() -> Component.literal(active ? job.statusMessage() : "No restart checkpoint is active."), false);
        } else if (active) {
            job.sendStatusInGame(source);
        } else {
            source.sendSuccess(() -> Component.literal("当前没有检查点任务。"), false);
        }
        return 1;
    }

    private String statusMessage() {
        if (failure != null) {
            return "Checkpoint recovery paused: " + failure.diagnostic();
        }
        if (recovering) {
            return waitingFor == null ? "Preparing checkpoint recovery."
                    : "Checkpoint recovery is waiting for " + waitingFor.diagnostic();
        }
        return requestedStop == null ? "No restart checkpoint is active." : "Checkpoint stop is queued.";
    }

    private void sendStatusInGame(CommandSourceStack source) {
        if (failure != null) {
            source.sendSuccess(() -> Component.literal("检查点恢复失败，世界保持暂停。").withStyle(ChatFormatting.RED), false);
            source.sendSuccess(() -> Component.literal(failure.chatMessage()), false);
        } else if (recovering) {
            if (waitingFor == null) {
                source.sendSuccess(() -> Component.literal("正在准备恢复检查点，世界保持暂停。"), false);
            } else {
                source.sendSuccess(() -> Component.literal("检查点正在等待恢复，世界保持暂停。"), false);
                int displayed = Math.min(3, waitingFor.details().size());
                for (CheckpointWait detail : waitingFor.details().subList(0, displayed)) {
                    source.sendSuccess(() -> Component.literal(detail.chatMessage()), false);
                }
                int other = waitingFor.total() - displayed;
                if (other > 0) {
                    source.sendSuccess(() -> Component.literal("另有 " + other + " 项尚未就绪。"), false);
                }
            }
        } else if (requestedStop != null) {
            source.sendSuccess(() -> Component.literal("已排队停服，正在等待本游戏刻结束。"), false);
        } else if (checkpointCommitted) {
            source.sendSuccess(() -> Component.literal("检查点已写入，服务器正在停服。"), false);
        } else if (paused) {
            source.sendSuccess(() -> Component.literal("正在写入检查点，请等待停服结果。"), false);
        } else {
            source.sendSuccess(() -> Component.literal("当前没有检查点任务。"), false);
        }
    }

    private static int retry(CommandSourceStack source) {
        CheckpointRestart job = current;
        if (job == null || job.server != source.getServer() || !job.recovering || job.dimensions == null) {
            String message = "There is no prepared checkpoint recovery to retry.";
            if (RoeCommandFeedback.isPlayer(source)) {
                message = job != null && job.server == source.getServer() && job.recovering
                        ? "尚未完成恢复准备，无法重试。请先运行 /checkpointRestart status。"
                        : "当前没有可重试的检查点恢复。";
            }
            source.sendFailure(Component.literal(message));
            return 0;
        }
        job.failure = null;
        job.startWaiting();
        RoeCommandFeedback.success(source, "Retrying checkpoint recovery.",
                Component.literal("已安排重新检查恢复条件，世界仍保持暂停。"), true);
        return 1;
    }

    private static int cancel(CommandSourceStack source) {
        CheckpointRestart job = current;
        if (job == null || job.server != source.getServer() || !job.recovering) {
            source.sendFailure(Component.literal(RoeCommandFeedback.isPlayer(source)
                    ? "当前没有可取消的检查点恢复。" : "No checkpoint recovery is active."));
            return 0;
        }
        boolean restartFzsd = isRestoringFzsdScore(job.server) && !job.recoveryApplied;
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
            job.failRecovery("Could not cancel checkpoint recovery",
                    "请检查检查点路径的访问权限及服务端日志。路径 " + job.file, exception);
            if (RoeCommandFeedback.isPlayer(source)) {
                source.sendFailure(Component.literal("取消检查点失败，世界仍保持暂停。"));
                source.sendFailure(Component.literal(job.failure.chatMessage()));
            }
            return 0;
        }
        if (restartFzsd) {
            try {
                FixedFzsdScore.resumeNormallyAfterCancel(job.server);
            } catch (IOException | RuntimeException exception) {
                LOGGER.error("Checkpoint cancellation resumed the world, but fzsd_score could not start", exception);
                source.sendFailure(Component.literal("The world resumed, but fzsd_score initialization failed. Check the server log."));
                return 0;
            }
        }
        RoeCommandFeedback.success(source, "Discarded the restart checkpoint and resumed the world.",
                Component.literal("已放弃本次检查点，世界已恢复运行。").withStyle(ChatFormatting.GREEN), true);
        return 1;
    }

    private void stopAtBoundary() {
        StopRequest request = requestedStop;
        try {
            finishStop(request);
        } finally {
            requestedStop = null;
        }
    }

    private void finishStop(StopRequest request) {
        CommandSourceStack source = request.source();
        boolean alreadyFrozen = server.tickRateManager().isFrozen();
        try {
            FakePlayerCheckpoint.checkCanCapture(server);
            paused = true;
            server.tickRateManager().setFrozen(true);
            saveCheckpoint();
        } catch (IOException | RuntimeException exception) {
            LOGGER.error("Checkpoint stop failed", exception instanceof RealPlayerSessions.CheckpointInventoryException inventory
                    ? CheckpointBlocker.legacyIo(inventory) : CheckpointBlocker.forLog(exception));
            paused = false;
            server.tickRateManager().setFrozen(alreadyFrozen);
            String reason = "Checkpoint stop failed: " + exception.getMessage();
            stopReceipt(request.requestId(), "rejected", reason);
            if (RoeCommandFeedback.isPlayer(source)) {
                source.sendFailure(Component.literal("检查点写入失败，已取消停服。"));
                source.sendFailure(Component.literal(stopFailureInGame(exception)));
            } else {
                source.sendFailure(Component.literal(reason));
            }
            return;
        }
        LOGGER.info("Checkpoint saved; stopping the server");
        try {
            RoeCommandFeedback.success(source, "Checkpoint saved; stopping the server",
                    Component.literal("检查点已写入，服务器正在停服。").withStyle(ChatFormatting.GREEN), true);
        } finally {
            stopReceipt(request.requestId(), "closing", "The restart checkpoint was saved.");
            runVanillaStop(source);
        }
    }

    private String stopFailureInGame(Exception exception) {
        if (exception instanceof RealPlayerSessions.CheckpointInventoryException inventory) {
            return "未能保护 " + String.join("、", inventory.players())
                    + " 的待合并物品。请检查服务端日志和恢复目录的访问权限。路径 " + inventory.pendingDirectory();
        }
        if (exception instanceof FileSystemException fileError && fileError.getFile() != null) {
            return "请检查存储路径、访问权限及服务端日志。路径 " + fileError.getFile();
        }
        String detail = CheckpointBlocker.chatMessage(exception);
        return detail == null ? "请查看服务端日志，处理错误后再试。" : detail;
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
            failRecovery("Could not prepare the restart checkpoint",
                    "准备恢复失败。请检查原配的完整世界存档及服务端日志。路径 " + file, exception);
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
            failRecovery("Could not apply the restart checkpoint",
                    "请检查文件访问权限和服务端日志。路径 " + file, exception);
        }
    }

    private boolean restoreWhenReady(long now) throws IOException {
        List<CheckpointWait> missing = new ArrayList<>();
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
            waitingFor = new RecoveryWaiting(List.copyOf(missing.subList(0, Math.min(missing.size(), 8))), missing.size());
            if (!reportedSlowRecovery && now - waitStartedAt >= SLOW_RECOVERY_AFTER) {
                reportedSlowRecovery = true;
                nextPoll = now + SLOW_POLL_INTERVAL;
                LOGGER.warn("Checkpoint recovery is still waiting for {} after 60 seconds; continuing automatic checks while paused",
                        waitingFor.diagnostic());
            }
            return false;
        }
        if (fzsdScoreState != null) {
            FixedFzsdScore.restore(server, fzsdScoreState);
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
            writeSnapshot(temporary, captureSnapshot(batch));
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

    private void backupAtBoundary() {
        OnlineCheckpointStage.Request request = requestedBackup;
        long started = System.nanoTime();
        long saveMillis = 0;
        try {
            requireFreeMarkerPath();
            request.requireTimeRemaining();
            if (RealPlayerSessions.hasActiveSession(server)) {
                throw new IOException("An active /realplayer inventory session prevents a stable online backup.");
            }
            UUID batch = null;
            CompoundTag snapshot = null;
            if (request.mode() == OnlineCheckpointStage.Mode.CHECKPOINT) {
                if (!checkpointBackupEnabled()) {
                    throw new IOException("Enable checkpointBackup and checkpointRestart to create a checkpoint backup.");
                }
                FakePlayerCheckpoint.checkCanCapture(server);
                batch = UUID.randomUUID();
                snapshot = captureSnapshot(batch, request.deadline());
            }
            request.requireTimeRemaining();
            long saveStarted = System.nanoTime();
            try {
                // This runs on the server thread at the same boundary as the state capture.
                // The native forced flush drains world and player writes without toggling save-off.
                saveWorld(batch);
            } finally {
                saveMillis = OnlineCheckpointStage.elapsedMillis(saveStarted);
            }
            if (!server.isRunning()) {
                throw new IOException("The server started shutting down during the backup save.");
            }
            request.requireTimeRemaining();
            if (snapshot != null) {
                var actors = snapshot.getList("fake_players").orElseThrow();
                GcaResidencyCheckpoint.verifySavedResidents(server, actors);
            }
            OnlineCheckpointStage.Result result = OnlineCheckpointStage.stage(request, batch, snapshot);
            OnlineCheckpointStage.ready(request, result, OnlineCheckpointStage.elapsedMillis(started), saveMillis);
        } catch (IOException | TimeoutException | RuntimeException exception) {
            LOGGER.warn("Online backup could not obtain a stable stage", CheckpointBlocker.forLog(exception));
            OnlineCheckpointStage.reject(request, OnlineCheckpointStage.elapsedMillis(started), saveMillis,
                    "Online backup staging failed: " + exception.getMessage());
        } finally {
            requestedBackup = null;
        }
    }

    private void requireFreeMarkerPath() throws IOException {
        CheckpointBlocker blocker = markerPathBlocker();
        if (blocker != null) {
            throw new CheckpointBlocker.Io(blocker.getMessage(), blocker.chatMessage());
        }
    }

    private CheckpointBlocker markerPathBlocker() {
        if (Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
            return new CheckpointBlocker("The restart checkpoint path already exists: " + file,
                    "旧检查点路径已占用。请先确认是否还需恢复。路径 " + file);
        }
        Path parent = file.getParent();
        if (Files.exists(parent, LinkOption.NOFOLLOW_LINKS) && !Files.isDirectory(parent)) {
            return new CheckpointBlocker("The restart checkpoint parent path is not a directory: " + parent,
                    "检查点的上级路径不是目录。请修复该路径。路径 " + parent);
        }
        if (!Files.notExists(file, LinkOption.NOFOLLOW_LINKS)) {
            return markerPathInaccessible();
        }
        return null;
    }

    private CheckpointBlocker markerPathInaccessible() {
        return new CheckpointBlocker("Could not inspect the restart checkpoint path. Check access to the world's data directory.",
                "无法检查存档路径。请核对目录访问权限。路径 " + file.getParent());
    }

    private void saveWorld(UUID batch) throws IOException {
        var failures = new CheckpointSaveFailures(server);
        writingBatch = batch;
        saveFailures = failures;
        try {
            boolean saved;
            try {
                saved = server.saveEverything(true, true, true);
                if (saved) {
                    // Vanilla queues POI writes in flushAll but only joins the terrain and entity workers.
                    // Keep the failure observer active until the separate POI workers drain.
                    for (var level : server.getAllLevels()) {
                        var poi = (CheckpointPoiStorageAccess) level.getPoiManager();
                        poi.roe$poiStorage().synchronize(true).join();
                    }
                }
            } catch (RuntimeException exception) {
                failures.verify();
                throw exception;
            }
            failures.verify();
            if (!saved) {
                throw new CheckpointBlocker.Io("The server did not save the world",
                        "服务器未能保存世界。请检查存档目录和服务端日志。路径 " + file.getParent());
            }
        } finally {
            saveFailures = null;
            writingBatch = null;
        }
        // Verify that the written level.dat decodes, and verify its batch for a checkpoint save.
        CheckpointSaveBatch.verifySaved(server, batch);
    }

    private CompoundTag captureSnapshot(UUID batch) throws IOException {
        return captureSnapshot(batch, Long.MAX_VALUE);
    }

    private CompoundTag captureSnapshot(UUID batch, long deadline) throws IOException {
        return captureSnapshot(batch, deadline, false);
    }

    private CompoundTag captureSnapshot(UUID batch, long deadline, boolean nativeFiles) throws IOException {
        Runnable checkActors = () -> NativeCutDeadline.require(deadline, "checkpoint actors");
        Runnable checkLevels = () -> NativeCutDeadline.require(deadline, "checkpoint level state");
        checkActors.run();
        ListTag actors = nativeFiles ? FakePlayerCheckpoint.captureNative(server, checkActors)
                : FakePlayerCheckpoint.capture(server, checkActors);
        CompoundTag snapshot = new CompoundTag();
        if (nativeFiles && FixedFzsdScore.isLoaded(server)) {
            snapshot.putInt("format", FZSD_SCORE_FORMAT);
            snapshot.put(FZSD_SCORE_STATE, FixedFzsdScore.capture(server, deadline));
        } else {
            snapshot.putInt("format", BOUND_FORMAT);
        }
        snapshot.putString(CheckpointSaveBatch.MARKER_TAG, batch.toString());
        checkLevels.run();
        snapshot.put("levels", CheckpointLevelState.capture(server, NBT_LIMIT, checkLevels));
        snapshot.put("fake_players", actors);
        checkLevels.run();
        return snapshot;
    }

    public record NativeBackupInputs(CompoundTag marker, Set<String> residents, Set<UUID> checkpointActors) {
        public void writeSidecar(Path path, UUID batch) throws IOException {
            if (marker == null || batch == null || !batch.equals(CheckpointSaveBatch.readMarkerBatch(marker))) {
                throw new IOException("The native backup does not contain this checkpoint batch");
            }
            writeSnapshot(path, marker);
            verifySnapshot(path, batch);
        }
    }

    /** Both native and ordinary staging use the same complete-tick checkpoint state. */
    public static NativeBackupInputs captureNativeBackup(MinecraftServer server, UUID batch) throws IOException {
        return captureNativeBackup(server, batch, Long.MAX_VALUE);
    }

    public static NativeBackupInputs captureNativeBackup(MinecraftServer server, UUID batch, long deadline) throws IOException {
        NativeCutDeadline.require(deadline, "checkpoint preflight");
        var job = current;
        if (job == null || job.server != server || !server.isSameThread() || !server.isRunning()
                || job.recovering || job.requestedStop != null || batch != null && !CarpetRoeSettings.checkpointRestart) {
            throw new IOException("The world is unavailable for an online checkpoint");
        }
        if (RealPlayerSessions.hasActiveSession(server)) {
            throw new IOException("An active /realplayer inventory session prevents a stable online backup");
        }
        CompoundTag marker = null;
        var actorIds = new HashSet<UUID>();
        var actorNames = new HashSet<String>();
        if (batch != null) {
            marker = job.captureSnapshot(batch, deadline, true);
            for (var item : marker.getList("fake_players").orElseThrow()) {
                NativeCutDeadline.require(deadline, "checkpoint actor roster");
                var actor = (CompoundTag) item;
                if (!actorIds.add(actor.read("uuid", UUIDUtil.CODEC).orElseThrow())
                        || !actorNames.add(actor.getString("name").orElseThrow())) {
                    throw new IOException("The checkpoint contains duplicated fake player identities");
                }
            }
        }
        var residents = new HashSet<String>();
        for (var player : server.getPlayerList().getPlayers()) {
            NativeCutDeadline.require(deadline, "native fake player roster");
            if (player instanceof carpet.patches.EntityPlayerMPFake && !residents.add(player.getPlainTextName())) {
                throw new IOException("The native fake player roster contains duplicated names");
            }
        }
        if (marker != null && !residents.equals(actorNames)) {
            throw new IOException("The native fake player roster differs from the checkpoint actors");
        }
        NativeCutDeadline.require(deadline, "native fake player roster");
        return new NativeBackupInputs(marker, Set.copyOf(residents), Set.copyOf(actorIds));
    }

    static void writeSnapshot(Path temporary, CompoundTag snapshot) throws IOException {
        NbtIo.writeCompressed(snapshot, temporary);
        try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.WRITE)) {
            channel.force(true);
        }
    }

    static ListTag verifySnapshot(Path temporary, UUID expectedBatch) throws IOException {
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
            throw new CheckpointBlocker.Io("The written restart checkpoint could not be read back: " + exception.getMessage(),
                    "无法读回验证刚写入的检查点。请检查服务端日志及存档目录。路径 " + temporary.getParent(),
                    CheckpointBlocker.forLog(exception));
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
        if (format != BOUND_FORMAT && format != FZSD_SCORE_FORMAT
                && !(allowLegacy && (format == LEGACY_FORMAT || format == UNBOUND_FORMAT))) {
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
        CompoundTag fzsdScore = null;
        if (format == FZSD_SCORE_FORMAT) {
            fzsdScore = root.getCompound(FZSD_SCORE_STATE)
                    .orElseThrow(() -> new IOException("Missing fzsd_score checkpoint state"));
            FixedFzsdScore.validate(fzsdScore);
        } else if (root.contains(FZSD_SCORE_STATE)) {
            throw new IOException("fzsd_score state requires the corresponding restart checkpoint format");
        }
        UUID batch = format >= BOUND_FORMAT ? CheckpointSaveBatch.readMarkerBatch(root) : null;
        return new Snapshot(format, batch, levels, actors, fzsdScore, budget.getUsage());
    }

    private void releaseSimulation() {
        failure = null;
        waitingFor = null;
        saved = null;
        fakePlayers = null;
        fzsdScoreState = null;
        unreadableRecovery = false;
        dimensions = null;
        recoveryBatch = null;
        recoveryApplied = false;
        recovering = false;
        paused = false;
        server.tickRateManager().setFrozen(false);
    }

    private void failRecovery(String message, String chatFallback, Exception exception) {
        String detail = CheckpointBlocker.chatMessage(exception);
        failure = new RecoveryFailure(message + ": " + exception.getMessage(), detail == null ? chatFallback : detail);
        LOGGER.error("{}; world remains paused", message, CheckpointBlocker.forLog(exception));
    }

    private record StopRequest(CommandSourceStack source, String requestId) {}

    private record RecoveryFailure(String diagnostic, String chatMessage) {}

    private record RecoveryWaiting(List<CheckpointWait> details, int total) {
        String diagnostic() {
            String causes = String.join(", ", details.stream().map(CheckpointWait::diagnostic).toList());
            return total == details.size() ? causes : causes + " and " + (total - details.size()) + " more";
        }
    }

    private record Snapshot(int format, UUID saveBatch, ListTag levels, ListTag fakePlayers, CompoundTag fzsdScore,
                            long nbtUsage) {}
}
