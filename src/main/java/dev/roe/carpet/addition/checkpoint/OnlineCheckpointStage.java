package dev.roe.carpet.addition.checkpoint;

import com.google.gson.JsonObject;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.logging.LogUtils;
import dev.roe.carpet.addition.checkpoint.storage.NativeBackupTransport;
import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.ModContainer;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.storage.LevelResource;
import org.slf4j.Logger;

final class OnlineCheckpointStage {
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final Pattern TOKEN = Pattern.compile("[0-9a-f]{32}");
    private static final Pattern RECEIPT = Pattern.compile(
            "roe-restart-checkpoint-consumed-[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}\\.dat");
    private static final String ENABLE = "carpet.roe.onlineCheckpoint";
    private static final String AUDITED_MODS = ENABLE + ".auditedMods";
    private static final Set<String> BUILTIN_STACK = Set.of(
            "minecraft", "java", "fabricloader", "fabric-api", "carpet", "carpet-roe-addition");
    private static final Path STAGE_ROOT = Path.of("roe-backup-stage");
    private static final Path DATA = Path.of("data");
    private static final Path SIDECAR = DATA.resolve("roe-online-backup-checkpoint.dat");
    private static final Path STARTUP_MARKER = DATA.resolve("roe-restart-checkpoint.dat");
    private static final Path WORLD_LOCK = Path.of("session.lock");
    private static final int MAX_BUDGET_MS = 30_000;
    // Do not queue a fresh capture behind a worker stuck in a filesystem call after its deadline.
    private static final ThreadPoolExecutor COPY_WORKER = new ThreadPoolExecutor(0, 1, 1, TimeUnit.MINUTES,
            new SynchronousQueue<>(), Thread.ofPlatform().daemon().name("ROE checkpoint stage").factory());
    // Accessed only by dedicated console commands and the complete-tick callback on the server thread.
    private static final Map<String, Path> PUBLISHED = new HashMap<>();

    private OnlineCheckpointStage() {}

    static void register(CommandDispatcher<CommandSourceStack> dispatcher, Predicate<CommandSourceStack> console) {
        dispatcher.register(Commands.literal("carpetroecheckpoint")
                .requires(console.and(Commands.hasPermission(Commands.LEVEL_OWNERS)))
                .then(stageCommand("capture", Mode.CHECKPOINT))
                .then(stageCommand("ordinary", Mode.NORMAL))
                .then(Commands.literal("capabilities")
                        .then(Commands.argument("requestId", StringArgumentType.word())
                                .executes(context -> reportCapabilities(context.getSource(),
                                        StringArgumentType.getString(context, "requestId")))))
                .then(Commands.literal("discard")
                        .then(Commands.argument("requestId", StringArgumentType.word())
                                .executes(context -> discard(context.getSource(),
                                        StringArgumentType.getString(context, "requestId"))))));
        NativeBackupTransport.register(dispatcher, console, CheckpointRestart::nativeBackup);
    }

    private static int reportCapabilities(CommandSourceStack source, String id) {
        if (!validToken(source, id)) {
            return 0;
        }
        LOGGER.info("CARPET_ROE_BACKUP_CAPABILITIES {} checkpoint={}", id, CheckpointRestart.checkpointBackupEnabled());
        return 1;
    }

    private static LiteralArgumentBuilder<CommandSourceStack> stageCommand(String command, Mode mode) {
        return Commands.literal(command)
                .then(Commands.argument("requestId", StringArgumentType.word())
                        .then(Commands.argument("limitMs", IntegerArgumentType.integer(1, MAX_BUDGET_MS))
                                .executes(context -> requestCapture(context.getSource(),
                                        StringArgumentType.getString(context, "requestId"),
                                        IntegerArgumentType.getInteger(context, "limitMs"), mode))));
    }

    private static int requestCapture(CommandSourceStack source, String id, int budgetMs, Mode mode) {
        if (!validToken(source, id)) {
            return 0;
        }
        MinecraftServer server = source.getServer();
        Path cwd = Path.of("").toAbsolutePath().normalize();
        Path world = server.getWorldPath(LevelResource.ROOT).toAbsolutePath().normalize();
        Request request = new Request(id, cwd, world, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(budgetMs), mode);
        if (!Boolean.getBoolean(ENABLE)) {
            return reject(request, 0, 0, "Online backup staging is disabled.");
        }
        if (!cwd.equals(world.getParent()) || STAGE_ROOT.equals(world.getFileName())) {
            return reject(request, 0, 0, "Backup staging requires a single top-level world directory.");
        }
        if (FabricLoader.getInstance().isModLoaded("c2me")) {
            return reject(request, 0, 0, "Online backup staging cannot verify C2ME region write and flush failures.");
        }
        List<String> unreviewed = unreviewedMods();
        if (!unreviewed.isEmpty()) {
            return reject(request, 0, 0, "Online backup staging has unreviewed mods: " + String.join(", ", unreviewed));
        }
        if (COPY_WORKER.getActiveCount() != 0) {
            return reject(request, 0, 0, "A previous checkpoint staging worker is still active.");
        }
        if (!CheckpointRestart.requestOnlineBackup(server, request)) {
            return reject(request, 0, 0, "Online backup staging is unavailable while disabled, recovering, or busy.");
        }
        return 1;
    }

    private static List<String> unreviewedMods() {
        Set<String> audited = Set.copyOf(Arrays.stream(System.getProperty(AUDITED_MODS, "").split(","))
                .map(String::strip).filter(id -> !id.isEmpty()).toList());
        return FabricLoader.getInstance().getAllMods().stream()
                .filter(mod -> mod.getContainingMod().isEmpty())
                .map(ModContainer::getMetadata).map(metadata -> metadata.getId())
                .filter(id -> !BUILTIN_STACK.contains(id) && !audited.contains(id))
                .sorted().toList();
    }

    private static boolean validToken(CommandSourceStack source, String id) {
        if (TOKEN.matcher(id).matches()) {
            return true;
        }
        source.sendFailure(Component.literal("Invalid online checkpoint request ID."));
        return false;
    }

    private static int discard(CommandSourceStack source, String id) {
        if (!validToken(source, id)) {
            return 0;
        }
        Path stage = PUBLISHED.remove(id);
        if (stage != null) {
            deleteLater(stage);
        }
        return 1;
    }

    static Result stage(Request request, UUID batch, CompoundTag snapshot) throws IOException, TimeoutException {
        request.requireTimeRemaining();
        CompletableFuture<Prepared> completion = new CompletableFuture<>();
        try {
            COPY_WORKER.execute(() -> prepare(request, batch, snapshot, completion));
        } catch (RejectedExecutionException exception) {
            throw new IOException("The checkpoint staging worker is still active.", exception);
        }
        Path ownedStage = null;
        boolean published = false;
        try {
            Prepared prepared = completion.get(request.nanosRemaining(), TimeUnit.NANOSECONDS);
            ownedStage = prepared.path();
            request.requireTimeRemaining();
            Path finalStage = ownedStage.resolveSibling(request.id());
            requireNewStage(finalStage);
            Files.move(ownedStage, finalStage, StandardCopyOption.ATOMIC_MOVE);
            ownedStage = finalStage;
            PUBLISHED.entrySet().removeIf(entry -> Files.notExists(entry.getValue(), LinkOption.NOFOLLOW_LINKS));
            request.requireTimeRemaining();
            PUBLISHED.put(request.id(), finalStage);
            published = true;
            return prepared.result();
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while waiting for checkpoint staging.", exception);
        } catch (TimeoutException exception) {
            throw new TimeoutException("Capture exceeded its time budget.");
        } catch (ExecutionException exception) {
            if (exception.getCause() instanceof TimeoutException timeout) {
                throw timeout;
            }
            throw new IOException("Could not prepare the checkpoint stage: " + exception.getCause().getMessage(),
                    exception.getCause());
        } finally {
            if (!published) {
                if (ownedStage != null) {
                    deleteLater(ownedStage);
                } else if (!completion.cancel(false) && !completion.isCompletedExceptionally()) {
                    deleteLater(completion.getNow(null).path());
                }
            }
        }
    }

    private static void prepare(Request request, UUID batch, CompoundTag snapshot,
                                CompletableFuture<Prepared> completion) {
        Path temporary = null;
        try {
            long started = System.nanoTime();
            Path stageRoot = request.cwd().resolve(STAGE_ROOT);
            Files.createDirectories(stageRoot);
            requirePlainDirectory(stageRoot);
            requirePlainDirectory(request.world());
            requireNewStage(stageRoot.resolve(request.id()));
            temporary = Files.createTempDirectory(stageRoot, "." + request.id() + "-");
            Path copy = Files.createDirectory(temporary.resolve(request.world().getFileName()));
            Map<Path, Entry> copied = new HashMap<>();
            scan(request, copy, copied, true);
            Map<Path, Entry> confirmed = new HashMap<>();
            scan(request, copy, confirmed, false);
            verifyInventory(copied, confirmed);
            CheckpointSaveBatch.readMatchingData(copy.resolve("level.dat"), batch);
            long bytes = copied.values().stream().mapToLong(Entry::size).sum();
            if (request.mode() == Mode.CHECKPOINT) {
                Path marker = copy.resolve(SIDECAR);
                Files.createDirectories(marker.getParent());
                CheckpointRestart.writeSnapshot(marker, snapshot);
                CheckpointRestart.verifySnapshot(marker, batch);
                bytes += Files.size(marker);
            }
            request.requireTimeRemaining();
            if (completion.complete(new Prepared(temporary, new Result(batch, bytes, elapsedMillis(started))))) {
                temporary = null;
            }
        } catch (Exception exception) {
            completion.completeExceptionally(exception);
        } finally {
            if (temporary != null) {
                deleteOwnedTree(temporary);
            }
        }
    }

    private static void verifyInventory(Map<Path, Entry> copied, Map<Path, Entry> confirmed) throws IOException {
        for (var original : copied.entrySet()) {
            Path path = original.getKey();
            Entry latest = confirmed.get(path);
            if (latest == null) {
                throw new IOException("World entry disappeared during checkpoint staging: " + path);
            }
            if (!latest.equals(original.getValue())) {
                throw new IOException("World entry metadata changed during checkpoint staging: " + path
                        + " (was " + original.getValue() + ", now " + latest + ")");
            }
        }
        for (Path path : confirmed.keySet()) {
            if (!copied.containsKey(path)) {
                throw new IOException("World entry appeared during checkpoint staging: " + path);
            }
        }
    }

    private static void scan(Request request, Path copy, Map<Path, Entry> inventory, boolean write)
            throws IOException {
        Path root = request.world();
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attrs) throws IOException {
                ensureCopyTime(request);
                Path relative = root.relativize(directory);
                if (!directory.equals(root) && excluded(relative)) {
                    return FileVisitResult.SKIP_SUBTREE;
                }
                requirePlainDirectory(directory);
                // NTFS can publish a previous child rename's directory timestamp after its file
                // handles close. Verify the directory's identity, complete membership and file bytes.
                inventory.put(relative, new Entry(true, 0, null, attrs.fileKey()));
                if (write && !directory.equals(root)) {
                    Files.createDirectory(copy.resolve(relative));
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                ensureCopyTime(request);
                Path relative = root.relativize(file);
                if (excluded(relative)) {
                    return FileVisitResult.CONTINUE;
                }
                if (!attrs.isRegularFile() || !file.toRealPath().equals(file)) {
                    throw new IOException("World contains a link or special entry: " + relative);
                }
                Path staged = copy.resolve(relative);
                if (write) {
                    Files.copy(file, staged, StandardCopyOption.COPY_ATTRIBUTES, LinkOption.NOFOLLOW_LINKS);
                } else if (!Files.isRegularFile(staged, LinkOption.NOFOLLOW_LINKS) || Files.mismatch(file, staged) != -1) {
                    throw new IOException("World file changed during checkpoint staging: " + relative);
                }
                inventory.put(relative, new Entry(false, attrs.size(), attrs.lastModifiedTime(), attrs.fileKey()));
                return FileVisitResult.CONTINUE;
            }
        });
    }

    private static boolean excluded(Path relative) {
        return relative.equals(WORLD_LOCK) || relative.equals(SIDECAR) || relative.equals(STARTUP_MARKER)
                || DATA.equals(relative.getParent()) && RECEIPT.matcher(relative.getFileName().toString()).matches();
    }

    private static void requireNewStage(Path path) throws IOException {
        if (!Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) {
            throw new FileAlreadyExistsException(path.toString());
        }
    }

    private static void requirePlainDirectory(Path path) throws IOException {
        if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS) || !path.toRealPath().equals(path)) {
            throw new IOException("Checkpoint staging cannot use a linked directory: " + path.getFileName());
        }
    }

    private static void ensureCopyTime(Request request) throws IOException {
        try {
            request.requireTimeRemaining();
        } catch (TimeoutException exception) {
            throw new IOException(exception.getMessage(), exception);
        }
    }

    private static void deleteLater(Path stage) {
        Thread.ofVirtual().name("ROE checkpoint stage cleanup").start(() -> deleteOwnedTree(stage));
    }

    private static void deleteOwnedTree(Path stage) {
        try {
            Files.walkFileTree(stage, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                    Files.delete(file);
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult postVisitDirectory(Path directory, IOException failure) throws IOException {
                    if (failure != null) {
                        throw failure;
                    }
                    Files.delete(directory);
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (java.nio.file.NoSuchFileException ignored) {
            // Prime Backup may have removed the published stage after consuming it.
        } catch (IOException exception) {
            LOGGER.warn("Could not remove owned checkpoint staging directory {}", stage.getFileName(), exception);
        }
    }

    static long elapsedMillis(long started) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
    }

    static void ready(Request request, Result result, long pauseMillis, long saveMillis) {
        String reason = request.mode() == Mode.CHECKPOINT
                ? "Stable staged checkpoint ready." : "Stable staged ordinary world ready.";
        logReceipt(request, "ready", pauseMillis, saveMillis, result, reason);
    }

    static int reject(Request request, long pauseMillis, long saveMillis, String reason) {
        logReceipt(request, "rejected", pauseMillis, saveMillis, null, reason);
        return 0;
    }

    private static void logReceipt(Request request, String status, long pauseMillis, long saveMillis, Result result,
                                   String reason) {
        JsonObject receipt = new JsonObject();
        receipt.addProperty("id", request.id());
        receipt.addProperty("status", status);
        receipt.addProperty("mode", request.mode().receiptValue);
        receipt.addProperty("pause_ms", pauseMillis);
        receipt.addProperty("save_ms", saveMillis);
        receipt.addProperty("reason", reason.length() > 512
                ? reason.substring(0, reason.offsetByCodePoints(0, Math.min(256, reason.codePointCount(0, reason.length()))))
                    + "… See the Minecraft server log." : reason);
        if (result != null) {
            receipt.addProperty("world_name", request.world().getFileName().toString());
            if (result.batch() != null) {
                receipt.addProperty("batch", result.batch().toString());
            }
            receipt.addProperty("bytes", result.bytes());
            receipt.addProperty("copy_ms", result.copyMillis());
        }
        LOGGER.info("CARPET_ROE_BACKUP_CAPTURE_V1 {}", receipt);
    }

    enum Mode {
        CHECKPOINT("checkpoint"),
        NORMAL("normal");

        private final String receiptValue;

        Mode(String receiptValue) {
            this.receiptValue = receiptValue;
        }
    }

    record Request(String id, Path cwd, Path world, long deadline, Mode mode) {
        long nanosRemaining() {
            return deadline - System.nanoTime();
        }

        void requireTimeRemaining() throws TimeoutException {
            if (nanosRemaining() <= 0) {
                throw new TimeoutException("Capture exceeded its time budget.");
            }
        }
    }

    record Result(UUID batch, long bytes, long copyMillis) {}

    private record Prepared(Path path, Result result) {}

    private record Entry(boolean directory, long size, FileTime modified, Object fileKey) {}
}
