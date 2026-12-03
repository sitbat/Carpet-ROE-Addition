package dev.roe.carpet.addition.checkpoint.storage;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.lang.reflect.InvocationTargetException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Collection;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.metadata.ModOrigin;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.storage.LevelResource;

/** Observes the filesystem domain of the fixed Replay stack without changing any replay operation. */
public final class FixedReplayWorldScope {
    private static final String REPLAY = "server-replay";
    private static final String SPLIT = "roe-replay-split";
    private static final String TRANSFER = "server_replay_transfer";
    private static final String CONFIG = "me.senseiwells.replay.ServerReplay";
    private static final String RECOVERY = "me.senseiwells.replay.processor.RecorderRecoverer";
    private static final String ARCADE = "net.casual.arcade.replay.";
    private static final int LIMIT = 32768;
    private static final ConcurrentHashMap<Path, Witness> PATHS = new ConcurrentHashMap<>();
    private static final AtomicLong GENERATION = new AtomicLong();
    private static final AtomicInteger STARTING = new AtomicInteger();
    private static final AtomicReference<String> BLOCKER = new AtomicReference<>();
    private static volatile boolean configKnown;

    private FixedReplayWorldScope() {}

    public static boolean installed() {
        return FabricLoader.getInstance().isModLoaded(REPLAY);
    }

    public static boolean ownsOptionalModule(String id) {
        return Distribution.VERIFIED && (REPLAY.equals(id) || SPLIT.equals(id) || TRANSFER.equals(id));
    }

    public static boolean supportedDistribution() {
        return Distribution.VERIFIED;
    }

    private static final class Distribution {
        static final boolean VERIFIED = verify();

        private static boolean verify() {
            var loader = FabricLoader.getInstance();
            var replay = loader.getModContainer(REPLAY).orElse(null);
            var arcade = loader.getModContainer("arcade-replay").orElse(null);
            if (replay == null || arcade == null || replay.getContainingMod().isPresent()) {
                return false;
            }
            var origin = arcade.getOrigin();
            return "3.6.0+26.3".equals(replay.getMetadata().getVersion().getFriendlyString())
                    && origin.getKind() == ModOrigin.Kind.NESTED && REPLAY.equals(origin.getParentModId())
                    && "0.14.0-beta.22".equals(arcade.getMetadata().getVersion().getFriendlyString())
                    && "META-INF/jars/arcade-replay-0.14.0-beta.22+26.3.jar".equals(origin.getParentSubLocation())
                    && FixedC2meDistribution.verifyJar(replay, "a19f17890a53e94164ff5d48c630ddf5c96cfdd5e584867fb830799c7cd92f49")
                    && reviewedOptional(SPLIT, "1.0.0", "51f516cf42d53ad305d26699e66d4ff57a69205baf26c5695550ddf05306a3bd")
                    && reviewedOptional(TRANSFER, "0.2.2+mc26.3", "3a2d00b4bf58144a1e1b701e4d80e8e0a5eb2f783b9d69eedc34884ef6687919");
        }

        private static boolean reviewedOptional(String id, String version, String sha256) {
            var mod = FabricLoader.getInstance().getModContainer(id).orElse(null);
            return mod == null || mod.getContainingMod().isEmpty()
                    && version.equals(mod.getMetadata().getVersion().getFriendlyString())
                    && FixedC2meDistribution.verifyJar(mod, sha256);
        }
    }

    public static void configuration() {
        try {
            for (Path root : currentRoots()) {
                directory(root, "ServerReplay configuration");
            }
            configKnown = true;
        } catch (ReflectiveOperationException | RuntimeException failure) {
            latch("Unable to witness the live ServerReplay configuration");
        }
    }

    public static void beginConfiguration() {
        STARTING.incrementAndGet();
        GENERATION.incrementAndGet();
    }

    public static void endConfiguration() {
        configuration();
        GENERATION.incrementAndGet();
        STARTING.decrementAndGet();
    }

    public static void directory(Path path, String owner) {
        remember(path, true, owner);
    }

    public static void file(Path path, String owner) {
        remember(path, false, owner);
    }

    public static void recording(Path path, String purpose) {
        try {
            if (path == null || path.getFileName() == null || path.getFileName().toString().isEmpty()) {
                latch("Missing native Replay recording path for " + purpose);
                return;
            }
            directory(path, purpose);
            String name = path.getFileName().toString();
            file(path.resolveSibling(name + ".zip"), purpose);
            file(path.resolveSibling(name + ".mcpr"), purpose);
            directory(path.resolveSibling(name + ".tmp"), purpose);
            directory(path.resolveSibling(name + ".cache"), purpose);
        } catch (RuntimeException failure) {
            latch("Unable to witness a native Replay recording path for " + purpose);
        }
    }

    private static void remember(Path raw, boolean tree, String owner) {
        if (BLOCKER.get() != null) {
            return;
        }
        try {
            Path path = raw.toAbsolutePath().normalize();
            Witness old = PATHS.get(path);
            if (old != null && (!tree || old.recursive())) {
                return;
            }
            // Count the update in flight before modifying the shared registry. The cut never waits for it.
            STARTING.incrementAndGet();
            try {
                GENERATION.incrementAndGet();
                if (PATHS.size() >= LIMIT && old == null) {
                    latch("Replay path witness limit reached");
                    return;
                }
                PATHS.merge(path, new Witness(path, tree, owner), (a, b) -> a.recursive() ? a : b);
            } finally {
                GENERATION.incrementAndGet();
                STARTING.decrementAndGet();
            }
        } catch (RuntimeException failure) {
            latch("Unable to observe the native Replay path for " + owner);
        }
    }

    private static void latch(String reason) {
        BLOCKER.compareAndSet(null, reason);
    }

    /** Verifies registered paths and the currently active/closing/recovery state off the simulation thread. */
    public static Prepared prepare(MinecraftServer server, long deadline, BooleanSupplier eligible) throws IOException {
        if (!installed()) {
            return null;
        }
        if (!supportedDistribution() || !configKnown || !server.isDedicatedServer() || server.isSameThread()) {
            throw new IOException("The reviewed ServerReplay path witnesses are unavailable");
        }
        configuration();
        verifyCurrentNativePaths();
        long epoch = GENERATION.get();
        if (STARTING.get() != 0) {
            throw new IOException("ServerReplay is changing its path scope");
        }
        Path world = server.getWorldPath(LevelResource.ROOT).toAbsolutePath().normalize();
        Path game = FabricLoader.getInstance().getGameDir().toAbsolutePath().normalize();
        var candidate = new Prepared(server, epoch, world, game.resolve("roe-backup-stage"), new ArrayList<>(PATHS.values()));
        validate(candidate, deadline, eligible);
        return candidate;
    }

    /** No file or reflective access at the world cut. */
    public static void atCut(MinecraftServer server, Prepared prepared) throws IOException {
        if (!installed()) {
            return;
        }
        if (prepared == null || prepared.server != server || !server.isSameThread()) {
            throw new IOException("No prepared ServerReplay external domain is available at the cut");
        }
        requireCurrent(prepared);
    }

    public static boolean isCurrent(Prepared prepared) {
        try {
            requireCurrent(prepared);
            return true;
        } catch (IOException expired) {
            return false;
        }
    }

    /** Re-check the same physical paths and mutation generation from the archive worker before publication. */
    public static void validate(Prepared prepared, long deadline, BooleanSupplier eligible) throws IOException {
        requireCurrent(prepared);
        Path config = FabricLoader.getInstance().getConfigDir().toAbsolutePath().normalize();
        try {
            var targets = new ArrayList<>(prepared.paths);
            targets.add(new Witness(config.resolve("server-replay"), true, "ServerReplay config and recovery journal"));
            targets.add(new Witness(config.resolve("server-replay/config.json"), false, "ServerReplay configuration file"));
            targets.add(new Witness(config.resolve("server-replay/recordings.json"), false, "ServerReplay recovery journal file"));
            targets.add(new Witness(config.resolve("ServerReplay"), true, "ServerReplay legacy config migration"));
            targets.add(new Witness(config.resolve("arcade/replays/packs"), true, "Arcade resource-pack cache"));
            for (Witness path : targets) {
                if (!eligible.getAsBoolean() || System.nanoTime() - deadline >= 0) {
                    throw new InterruptedIOException("ServerReplay path proof expired");
                }
                outside(path, prepared.world, prepared.stages);
            }
        } catch (InterruptedIOException expired) {
            throw expired;
        } catch (IOException | RuntimeException unsafe) {
            latch(unsafe.getMessage() == null ? "Unverifiable ServerReplay path" : unsafe.getMessage());
            throw new IOException("Unable to prove ServerReplay is outside the backed-up world: " + BLOCKER.get(), unsafe);
        }
        requireCurrent(prepared);
    }

    private static void requireCurrent(Prepared prepared) throws IOException {
        String failure = BLOCKER.get();
        if (failure != null) {
            throw new IOException("ServerReplay scope is unsafe: " + failure);
        }
        if (prepared == null || !prepared.server.isRunning() || STARTING.get() != 0 || GENERATION.get() != prepared.epoch) {
            throw new IOException("ServerReplay changed its external path scope after preparation");
        }
    }

    private static void outside(Witness witness, Path world, Path stages) throws IOException {
        Path path = witness.path();
        rejectOverlap(path, witness, world, stages);
        Path existing = path;
        while (existing != null) {
            try {
                Files.readAttributes(existing, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                break;
            } catch (NoSuchFileException absent) {
                existing = existing.getParent();
            }
        }
        if (existing == null) {
            throw new IOException("Unable to verify filesystem ancestry for " + witness.owner());
        }
        Path actual = existing.toRealPath().resolve(existing.relativize(path)).normalize();
        rejectOverlap(actual, witness, world, stages);
        if (!actual.equals(path)) {
            throw new IOException("ServerReplay path traverses a filesystem link: " + witness.owner() + " (" + path + ")");
        }
    }

    private static void rejectOverlap(Path path, Witness witness, Path world, Path stages) throws IOException {
        if (path.startsWith(world) || path.startsWith(stages)
                || witness.recursive() && (world.startsWith(path) || stages.startsWith(path))) {
            throw new IOException("ServerReplay path overlaps the world or backup staging: " + witness.owner() + " (" + path + ")");
        }
    }

    private static Collection<Path> currentRoots() throws ReflectiveOperationException {
        Object config = Class.forName(CONFIG).getMethod("getConfig").invoke(null);
        return ((Collection<?>) config.getClass().getMethod("getRootRecordingPaths").invoke(config)).stream()
                .map(Path.class::cast).toList();
    }

    private static void verifyCurrentNativePaths() throws IOException {
        try {
            for (String recorder : new String[]{"player.ReplayPlayerRecorders", "chunk.ReplayChunkRecorders"}) {
                Class<?> type = Class.forName(ARCADE + "recorder." + recorder);
                for (String state : new String[]{"recorders", "closing"}) {
                    for (Object recorderInstance : (Collection<?>) type.getMethod(state).invoke(null)) {
                        recording((Path) recorderInstance.getClass().getMethod("getLocation").invoke(recorderInstance), "Replay " + state);
                    }
                }
            }
            var recovery = Class.forName(RECOVERY);
            var journal = (Collection<?>) recovery.getMethod("access$getRecordings$p").invoke(null);
            for (Object path : journal.toArray()) {
                recording((Path) path, "Replay recovery journal");
            }
            var running = (Collection<?>) recovery.getMethod("access$getRecovering$p").invoke(null);
            for (Object pair : running.toArray()) {
                Object job = pair.getClass().getMethod("getSecond").invoke(pair);
                Class<?> jobType = Class.forName("kotlinx.coroutines.Job");
                if (!(Boolean) jobType.getMethod("isCompleted").invoke(job)) {
                    recording((Path) pair.getClass().getMethod("getFirst").invoke(pair), "pending Replay recovery");
                }
            }
        } catch (ReflectiveOperationException | RuntimeException unavailable) {
            Throwable cause = unavailable instanceof InvocationTargetException reflected && reflected.getCause() != null
                    ? reflected.getCause() : unavailable;
            throw new IOException("Unable to recheck active, closing, or recovering Replay paths", cause);
        }
    }

    private record Witness(Path path, boolean recursive, String owner) {}

    public static final class Prepared {
        private final MinecraftServer server;
        private final long epoch;
        private final Path world;
        private final Path stages;
        private final Collection<Witness> paths;

        private Prepared(MinecraftServer server, long epoch, Path world, Path stages, Collection<Witness> paths) {
            this.server = server;
            this.epoch = epoch;
            this.world = world;
            this.stages = stages;
            this.paths = paths;
        }

        public int witnessCount() {
            return paths.size();
        }
    }
}
