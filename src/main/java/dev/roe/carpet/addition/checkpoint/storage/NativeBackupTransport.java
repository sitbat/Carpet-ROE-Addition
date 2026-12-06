package dev.roe.carpet.addition.checkpoint.storage;

import com.google.gson.JsonObject;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.world.level.storage.LevelResource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Dedicated-console V2 transport. The host owns coverage, capture semantics, and the sealed baseline lease. */
public final class NativeBackupTransport implements AutoCloseable {
    private static final Logger LOGGER = LoggerFactory.getLogger("ROE Native Backup Transport");
    private static final Pattern ID = Pattern.compile("[0-9a-f]{32}");
    private static final Pattern WORLD_NAME = Pattern.compile("[a-zA-Z0-9._-]+");
    private static final int RECENT_REQUESTS = 8_192;
    private static final long TRANSITION_GRACE_NANOS = TimeUnit.SECONDS.toNanos(2);

    public enum Mode {
        CHECKPOINT, NORMAL
    }

    @FunctionalInterface
    public interface Preflight {
        /** Acquire a lease for the exact live world only when all save producers are covered. No filesystem work here. */
        OwnershipLease acquire(MinecraftServer server, Mode mode, String worldName, long cutDeadlineNanos) throws Exception;
    }

    public interface OwnershipLease extends AutoCloseable {
        SealedWorldBaseline baseline();

        default boolean needsPreparation() {
            return false;
        }

        /** Runs once on a worker before a later cut. Live simulation state belongs to capture. */
        default void prepare(long deadlineNanos, BooleanSupplier eligible) throws Exception {}

        /** Called at the complete-tick boundary. Return only detached state, with no live-world archive reads pending. */
        Captured capture(UUID checkpointBatch, long cutDeadlineNanos) throws Exception;

        /** Final worker-side proof, after manifest creation and before the directory is published. */
        default void validateBeforePublish(long deadlineNanos, BooleanSupplier eligible) throws Exception {}

        /** Cheap thread-safe revocation check. May be called from the archive worker. */
        boolean isCurrent();

        /** Releases only this lease. The baseline owner controls its shared lifetime. */
        @Override
        void close() throws Exception;
    }

    @FunctionalInterface
    public interface ArchiveOverlay {
        /** Write the already captured owner data and optional checkpoint sidecar into the private archive world. */
        void write(Path privateWorld, long archiveDeadlineNanos, BooleanSupplier eligible) throws Exception;
    }

    public record Captured(FixedC2meNativeCut cut, ArchiveOverlay overlay, long checkpointNanos) {
        public Captured(FixedC2meNativeCut cut, ArchiveOverlay overlay) {
            this(cut, overlay, 0);
        }

        public Captured {
            Objects.requireNonNull(cut, "native cut");
            Objects.requireNonNull(overlay, "owner archive overlay");
        }
    }

    private final MinecraftServer server;
    private final Preflight preflight;
    private final long archiveBudgetNanos;
    // Server-thread state. A record remains while the bridge can still ask us to discard its stage.
    private final LinkedHashMap<String, Staged> recent = new LinkedHashMap<>();
    private Request active;
    private volatile boolean closed;

    public NativeBackupTransport(MinecraftServer server, Preflight preflight, Duration archiveBudget) {
        this.server = Objects.requireNonNull(server, "server");
        this.preflight = Objects.requireNonNull(preflight, "complete-world preflight");
        archiveBudgetNanos = archiveBudget.toNanos();
        if (archiveBudgetNanos <= 0) {
            throw new IllegalArgumentException("Archive budget must be positive");
        }
    }

    /** The existing dedicated console predicate must identify the server's own console source. */
    public static void register(CommandDispatcher<CommandSourceStack> dispatcher, Predicate<CommandSourceStack> console,
                                Function<MinecraftServer, NativeBackupTransport> lookup) {
        var allowed = console.and(Commands.hasPermission(Commands.LEVEL_OWNERS));
        dispatcher.register(Commands.literal("carpetroecheckpoint").requires(allowed)
                .then(snapshot("snapshot", Mode.CHECKPOINT, allowed, lookup))
                .then(snapshot("snapshotNormal", Mode.NORMAL, allowed, lookup))
                .then(Commands.literal("discardSnapshot").requires(allowed)
                        .then(Commands.argument("requestId", StringArgumentType.word()).executes(context -> {
                            var source = context.getSource();
                            String id = StringArgumentType.getString(context, "requestId");
                            var transport = allowed.test(source) && ID.matcher(id).matches() ? lookup.apply(source.getServer()) : null;
                            return transport == null ? 0 : transport.discard(id);
                        }))));
    }

    private static LiteralArgumentBuilder<CommandSourceStack> snapshot(String literal, Mode mode,
            Predicate<CommandSourceStack> allowed, Function<MinecraftServer, NativeBackupTransport> lookup) {
        return Commands.literal(literal).requires(allowed)
                .then(Commands.argument("requestId", StringArgumentType.word())
                        .then(Commands.argument("limitMs", IntegerArgumentType.integer(1, 30_000)).executes(context -> {
                            var source = context.getSource();
                            String id = StringArgumentType.getString(context, "requestId");
                            if (!allowed.test(source) || !ID.matcher(id).matches()) {
                                return 0;
                            }
                            var transport = lookup.apply(source.getServer());
                            if (transport == null || transport.server != source.getServer()) {
                                reject(id, "Complete native world ownership and its sealed baseline are not available");
                                return 0;
                            }
                            return transport.request(id, mode, IntegerArgumentType.getInteger(context, "limitMs"));
                        })));
    }

    private int request(String id, Mode mode, int limitMs) {
        requireServerThread();
        if (recent.containsKey(id) || active != null && active.id.equals(id)) {
            return 0;
        }
        recent.put(id, null);
        while (recent.size() > RECENT_REQUESTS) {
            recent.pollFirstEntry();
        }
        if (closed || !server.isRunning() || !(server instanceof DedicatedServer) || active != null) {
            reject(id, "Native backup is closing, unavailable, or already in flight");
            return 0;
        }
        var cwd = Path.of("").toAbsolutePath().normalize();
        var world = server.getWorldPath(LevelResource.ROOT).toAbsolutePath().normalize();
        String name = world.getFileName() == null ? "" : world.getFileName().toString();
        if (!cwd.equals(world.getParent()) || !WORLD_NAME.matcher(name).matches() || name.endsWith(".")
                || name.equals("roe-backup-stage")) {
            reject(id, "Native backup requires one physical top-level world directory");
            return 0;
        }
        active = new Request(id, mode, limitMs, cwd, world);
        return 1;
    }

    /** Invoke on the simulation thread after a complete logical tick and before the next one starts. */
    public void boundary() {
        requireServerThread();
        var request = active;
        if (closed || request == null || request.started) {
            return;
        }
        if (request.cancelled.get() || !server.isRunning()) {
            cancelPreparation(request);
            active = null;
            return;
        }

        OwnershipLease prepared = null;
        var preparation = request.preparation;
        if (preparation != null) {
            if (System.nanoTime() - preparation.deadline >= 0) {
                cancelPreparation(request);
                finishFailure(request, new TimeoutException("Native backup preparation reached its deadline"));
                return;
            }
            var result = preparation.result.getNow(null);
            if (result == null) {
                return;
            }
            request.preparation = null;
            if (result.failure != null) {
                finishFailure(request, result.failure);
                return;
            }
            prepared = result.lease;
        }
        capture(request, prepared);
    }

    private void capture(Request request, OwnershipLease lease) {
        request.started = true;
        long started = System.nanoTime();
        long deadline = started + TimeUnit.MILLISECONDS.toNanos(request.limitMs);
        long observedTick = -1;
        Captured captured = null;
        try {
            NativeCutDeadline.require(deadline, "native preflight");
            boolean needsAcquisition = lease == null;
            if (needsAcquisition) {
                lease = preflight.acquire(server, request.mode, request.world.getFileName().toString(), deadline);
            }
            if (lease == null || !lease.isCurrent()) {
                throw new IOException("Complete native world ownership is not available");
            }
            var baseline = lease.baseline();
            if (baseline == null) {
                throw new IOException("No independent sealed baseline is available");
            }
            NativeCutDeadline.require(deadline, "native preflight");
            if (needsAcquisition && lease.needsPreparation()) {
                startPreparation(request, lease);
                return;
            }
            long tick = server.overworld().getGameTime();
            observedTick = tick;
            var batch = request.mode == Mode.CHECKPOINT ? UUID.randomUUID() : null;
            long preflightNanos = System.nanoTime() - started;
            captured = lease.capture(batch, deadline);
            long elapsed = System.nanoTime() - started;
            if (captured == null || server.overworld().getGameTime() != tick || captured.cut().residentTerrain().tick() != tick
                    || elapsed > TimeUnit.MILLISECONDS.toNanos(request.limitMs) || !lease.isCurrent()) {
                throw new IOException("The native backup did not complete with full ownership within one eligible cut");
            }
            var pinnedLease = lease;
            var nativeCut = captured;
            long archiveDeadline = System.nanoTime() + archiveBudgetNanos;
            Thread.ofVirtual().name("roe-native-backup-archive").start(() ->
                    archive(request, pinnedLease, baseline, nativeCut, batch, tick, elapsed, archiveDeadline));
            lease = null;
            captured = null;
            LOGGER.info("ROE_NATIVE_BACKUP sealed id={} mode={} gt={} cut_ns={}", request.id, request.mode, tick, elapsed);
            var timing = nativeCut.cut().timing();
            LOGGER.info("ROE_NATIVE_BACKUP_TIMING id={} preflight_ns={} marker_ns={} terrain_ns={} cold_ns={} aux_ns={} entities_poi_ns={}",
                    request.id, preflightNanos, nativeCut.checkpointNanos(), timing.residentTerrain(), timing.coldTerrain(),
                    timing.auxiliary(), timing.entitiesAndPoi());
        } catch (Exception failure) {
            releaseLater(lease, captured);
            if ((failure instanceof FixedC2meActiveTerrain.TransitionInProgress
                    || failure instanceof FixedFzsdScore.PendingCallbacks)
                    && System.nanoTime() - request.submitted < TRANSITION_GRACE_NANOS) {
                request.started = false;
                return;
            }
            LOGGER.info("ROE_NATIVE_BACKUP cut_rejected id={} mode={} gt={} cut_ns={} limit_ms={}", request.id,
                    request.mode, observedTick, System.nanoTime() - started, request.limitMs);
            finishFailure(request, failure);
        }
    }

    private void startPreparation(Request request, OwnershipLease lease) {
        var preparation = new Preparation(System.nanoTime() + archiveBudgetNanos);
        Thread.ofVirtual().name("roe-native-backup-prepare").start(() -> prepare(request, lease, preparation));
        request.preparation = preparation;
        request.started = false;
    }

    private void prepare(Request request, OwnershipLease lease, Preparation preparation) {
        BooleanSupplier eligible = () -> eligible(request) && lease.isCurrent()
                && System.nanoTime() - preparation.deadline < 0;
        boolean handedOff = false;
        try {
            requireEligible(eligible);
            lease.prepare(preparation.deadline, eligible);
            requireEligible(eligible);
            handedOff = preparation.result.complete(new Prepared(lease, null));
        } catch (Exception failure) {
            preparation.result.complete(new Prepared(null, failure));
        } finally {
            if (!handedOff) {
                release(lease, null);
            }
        }
    }

    private static void cancelPreparation(Request request) {
        var preparation = request.preparation;
        request.preparation = null;
        // A completed future hands ownership to the simulation thread. Otherwise the worker still owns it.
        if (preparation != null && !preparation.result.cancel(false)) {
            releaseLater(preparation.result.getNow(null).lease, null);
        }
    }

    private void archive(Request request, OwnershipLease lease, SealedWorldBaseline baseline, Captured captured, UUID batch,
                         long tick, long captureNanos, long deadline) {
        Path temporary = null;
        Staged published = null;
        try {
            BooleanSupplier eligible = () -> eligible(request) && lease.isCurrent() && System.nanoTime() - deadline < 0;
            JsonObject reply;
            try (lease; var cut = captured.cut()) {
                requireEligible(eligible);
                var cwd = request.cwd.toRealPath();
                if (!request.world.toRealPath().equals(cwd.resolve(request.world.getFileName()))) {
                    throw new IOException("The native backup world path is redirected");
                }
                requireNoStartupMarker(request.world);
                var root = stageRoot(cwd);
                temporary = Files.createTempDirectory(root, ".native-");
                var world = temporary.resolve(request.world.getFileName());
                baseline.materialize(world, eligible);
                NativeCheckpointArchive.write(cut, world, deadline, eligible);
                captured.overlay().write(world, deadline, eligible);
                reply = NativeBackupManifest.seal(temporary, world.getFileName().toString(), request.id,
                        tick, batch, captureNanos, eligible);
                requireEligible(eligible);
                cut.requireHealthy();
                lease.validateBeforePublish(deadline, eligible);
                requireNoStartupMarker(request.world);
                published = publish(root, temporary, world, request, reply, eligible);
            }
            // Once the ownership lease is released, the sealed archive is self-contained.
            request.stage.set(published);
            published = null;
            if (!eligible(request) || System.nanoTime() - deadline >= 0) {
                throw new TimeoutException("Native backup publication expired before its receipt");
            }
            server.execute(() -> ready(request, reply, deadline, lease::isCurrent, captured.cut()));
        } catch (Exception failure) {
            cleanup(request.stage.getAndSet(null));
            cleanup(published);
            if (!closed && server.isRunning()) {
                server.execute(() -> finishFailure(request, failure));
            }
        } finally {
            deleteTree(temporary);
        }
    }

    private static Path stageRoot(Path cwd) throws IOException {
        Path root = cwd.resolve("roe-backup-stage");
        try {
            Files.createDirectory(root);
        } catch (FileAlreadyExistsException existing) {
            // The existing root may hold PB-owned published points.
        }
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS) || !root.toRealPath().equals(root)) {
            throw new IOException("The native backup staging root is not a physical directory");
        }
        return root;
    }

    private static void requireNoStartupMarker(Path world) throws IOException {
        Path data = world.resolve("data");
        Path marker = data.resolve("roe-restart-checkpoint.dat");
        if (Files.exists(data, LinkOption.NOFOLLOW_LINKS) && !Files.isDirectory(data, LinkOption.NOFOLLOW_LINKS)
                || !Files.notExists(marker, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("The live startup checkpoint path is occupied or inaccessible");
        }
    }

    private static Staged publish(Path root, Path temporary, Path world, Request request, JsonObject reply,
                                  BooleanSupplier eligible) throws IOException {
        requireEligible(eligible);
        Path target = Files.createDirectory(root.resolve(request.id));
        var ownership = Files.readAttributes(target, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        var owned = new Staged(root, target, ownership.fileKey(), ownership.creationTime(),
                reply.get("manifest_sha256").getAsString());
        boolean moved = false;
        try {
            Files.move(world, target.resolve(world.getFileName()), StandardCopyOption.ATOMIC_MOVE);
            Files.move(temporary.resolve(NativeBackupManifest.FILENAME), target.resolve(NativeBackupManifest.FILENAME),
                    StandardCopyOption.ATOMIC_MOVE);
            requireEligible(eligible);
            moved = true;
            return owned;
        } finally {
            if (!moved && sameDirectory(owned)) {
                deleteTree(target);
            }
        }
    }

    private void ready(Request request, JsonObject reply, long deadline, BooleanSupplier ownership,
                       FixedC2meNativeCut cut) {
        var stage = request.stage.getAndSet(null);
        if (active != request || stage == null || !eligible(request) || System.nanoTime() - deadline >= 0) {
            cleanupLater(stage);
            finishFailure(request, new IOException("Native backup was cancelled before publication"));
            return;
        }
        try {
            if (!ownership.getAsBoolean()) {
                throw new IOException("Native mod or player file ownership was lost before publication");
            }
            cut.requirePublicationHealthy();
        } catch (IOException | RuntimeException failure) {
            cleanupLater(stage);
            finishFailure(request, failure);
            return;
        }
        recent.put(request.id, stage);
        active = null;
        LOGGER.info("CARPET_ROE_BACKUP_CAPTURE_V2 {}", reply);
    }

    private int discard(String id) {
        requireServerThread();
        if (active != null && active.id.equals(id)) {
            var request = active;
            request.cancelled.set(true);
            cancelPreparation(request);
            cleanupLater(request.stage.getAndSet(null));
            if (!request.started) {
                active = null;
            }
            return 1;
        }
        if (recent.containsKey(id)) {
            cleanupLater(recent.put(id, null));
            return 1;
        }
        return 0;
    }

    private void finishFailure(Request request, Exception failure) {
        if (active != request) {
            return;
        }
        active = null;
        if (!request.cancelled.get() && !closed) {
            LOGGER.warn("Native backup failed id={}", request.id, failure);
            reject(request.id, failure.getMessage() == null ? failure.getClass().getSimpleName() : failure.getMessage());
        }
    }

    private static void reject(String id, String reason) {
        var reply = new JsonObject();
        reply.addProperty("id", id);
        reply.addProperty("status", "rejected");
        reply.addProperty("reason", reason.substring(0, Math.min(360, reason.length())));
        LOGGER.info("CARPET_ROE_BACKUP_CAPTURE_V2 {}", reply);
    }

    private boolean eligible(Request request) {
        return !closed && server.isRunning() && !request.cancelled.get();
    }

    private static void requireEligible(BooleanSupplier eligible) throws InterruptedIOException {
        if (!eligible.getAsBoolean()) {
            throw new InterruptedIOException("Native backup was cancelled or reached its deadline");
        }
    }

    @Override
    public void close() {
        requireServerThread();
        closed = true;
        if (active != null) {
            active.cancelled.set(true);
            cancelPreparation(active);
            cleanupLater(active.stage.getAndSet(null));
            active = null;
        }
        // A successfully advertised directory may still be in use by PB after the old JVM exits.
        recent.clear();
    }

    private void requireServerThread() {
        if (!server.isSameThread()) {
            throw new IllegalStateException("Native backup lifecycle must run on the simulation thread");
        }
    }

    private static void releaseLater(OwnershipLease lease, Captured captured) {
        if (lease != null) {
            Thread.ofVirtual().name("roe-native-backup-release").start(() -> release(lease, captured));
        }
    }

    private static void release(OwnershipLease lease, Captured captured) {
        try (lease; var cut = captured == null ? null : captured.cut()) {
            // Lease and pins may release a retired baseline outside the simulation thread.
        } catch (Exception failure) {
            LOGGER.warn("Unable to release the rejected native backup cut", failure);
        }
    }

    private static void cleanupLater(Staged stage) {
        if (stage != null) {
            Thread.ofVirtual().name("roe-native-backup-cleanup").start(() -> cleanup(stage));
        }
    }

    private static void cleanup(Staged stage) {
        if (stage == null || !sameDirectory(stage)) {
            return;
        }
        try {
            Path manifest = stage.path.resolve(NativeBackupManifest.FILENAME);
            if (Files.isRegularFile(manifest, LinkOption.NOFOLLOW_LINKS)) {
                var digest = MessageDigest.getInstance("SHA-256");
                byte[] bytes = new byte[64 * 1024];
                try (var input = Files.newInputStream(manifest)) {
                    for (int count; (count = input.read(bytes)) != -1;) {
                        digest.update(bytes, 0, count);
                    }
                }
                if (stage.manifestSha.equals(HexFormat.of().formatHex(digest.digest())) && sameDirectory(stage)) {
                    deleteTree(stage.path);
                }
            }
        } catch (Exception failure) {
            LOGGER.warn("Unable to verify native backup stage ownership for cleanup", failure);
        }
    }

    private static boolean sameDirectory(Staged stage) {
        try {
            if (!stage.root.equals(stage.path.getParent()) || !stage.path.toRealPath().equals(stage.path)) {
                return false;
            }
            var info = Files.readAttributes(stage.path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            return info.isDirectory() && Objects.equals(stage.fileKey, info.fileKey())
                    && stage.created.equals(info.creationTime());
        } catch (IOException disappeared) {
            return false;
        }
    }

    private static void deleteTree(Path root) {
        if (root == null || !Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        try {
            requirePhysicalDirectory(root);
            Files.walkFileTree(root, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attributes) throws IOException {
                    requirePhysicalDirectory(directory);
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                    requirePhysicalDirectory(file.getParent());
                    Files.deleteIfExists(file);
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult postVisitDirectory(Path directory, IOException failure) throws IOException {
                    if (failure != null) {
                        throw failure;
                    }
                    requirePhysicalDirectory(directory);
                    Files.deleteIfExists(directory);
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException failure) {
            LOGGER.warn("Unable to clean private native backup stage", failure);
        }
    }

    private static void requirePhysicalDirectory(Path directory) throws IOException {
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS) || !directory.equals(directory.toRealPath())) {
            throw new IOException("The native backup cleanup directory was redirected: " + directory);
        }
    }

    private static final class Request {
        final String id;
        final Mode mode;
        final int limitMs;
        final Path cwd;
        final Path world;
        final long submitted = System.nanoTime();
        final AtomicBoolean cancelled = new AtomicBoolean();
        final AtomicReference<Staged> stage = new AtomicReference<>();
        Preparation preparation;
        boolean started;

        Request(String id, Mode mode, int limitMs, Path cwd, Path world) {
            this.id = id;
            this.mode = mode;
            this.limitMs = limitMs;
            this.cwd = cwd;
            this.world = world;
        }
    }

    private static final class Preparation {
        final long deadline;
        final CompletableFuture<Prepared> result = new CompletableFuture<>();

        Preparation(long deadline) {
            this.deadline = deadline;
        }
    }

    private record Prepared(OwnershipLease lease, Exception failure) {}

    private record Staged(Path root, Path path, Object fileKey, FileTime created, String manifestSha) {}
}
