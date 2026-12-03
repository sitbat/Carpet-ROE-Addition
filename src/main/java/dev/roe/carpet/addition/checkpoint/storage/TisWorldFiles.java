package dev.roe.carpet.addition.checkpoint.storage;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.storage.LevelResource;

/** Process-owned TIS settings and runtime classification of the configurable recorder output. */
public final class TisWorldFiles {
    private static final String ID = "carpet-tis-addition";
    private static final String SHA = "435bb82c1941ebadf5c2c173a1db487c24cdc1a4f19d2d2ee86e67155f8e0477";
    private static final Path CONFIG = Path.of("config", "carpettisaddition");
    private static final Path LOGGER = CONFIG.resolve("logger_subscriptions.json");
    private static final Path LIFETIME = CONFIG.resolve("lifetime").resolve("recorder_config.json");
    private static volatile Session active;

    private static final class Attestation {
        static final boolean PINNED = verifyJar();
    }

    private static final class Session {
        final MinecraftServer server;
        final Path world;
        final Path cwd;
        final AtomicReference<String> failure = new AtomicReference<>();
        final AtomicLong loggerSubmitted = new AtomicLong();
        final AtomicLong loggerSettled = new AtomicLong();
        final Set<Path> unopenedRecorders = ConcurrentHashMap.newKeySet();

        Session(MinecraftServer server) {
            this.server = server;
            this.cwd = Path.of("").toAbsolutePath().normalize();
            this.world = server.getWorldPath(LevelResource.ROOT).toAbsolutePath().normalize();
        }

        void fail(String reason) {
            failure.compareAndSet(null, reason);
        }
    }

    private TisWorldFiles() {}

    public static boolean usesPinnedMixins() {
        return FixedC2meDistribution.nativeBackupRequested() && FabricLoader.getInstance().isModLoaded(ID) && Attestation.PINNED;
    }

    private static boolean verifyJar() {
        var paths = FabricLoader.getInstance().getModContainer(ID).orElseThrow().getOrigin().getPaths();
        if (paths.size() != 1 || !Files.isRegularFile(paths.getFirst(), LinkOption.NOFOLLOW_LINKS)) {
            return false;
        }
        try (var stream = Files.newInputStream(paths.getFirst())) {
            var sha = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[64 * 1024];
            for (int read; (read = stream.read(buffer)) >= 0;) {
                sha.update(buffer, 0, read);
            }
            return SHA.equals(HexFormat.of().formatHex(sha.digest()));
        } catch (IOException | NoSuchAlgorithmException failure) {
            return false;
        }
    }

    public static void attach(MinecraftServer server) {
        if (!usesPinnedMixins()) {
            return;
        }
        if (active != null && active.server == server) {
            return;
        }
        var session = new Session(server);
        active = session;
        try {
            requireOutsideWorld(session, session.cwd.resolve(LOGGER));
            requireOutsideWorld(session, session.cwd.resolve(LIFETIME));
            requireOutsideWorld(session, session.cwd.resolve(CONFIG).resolve("mapping"));
        } catch (IOException | RuntimeException failure) {
            session.fail("TIS process configuration ownership could not be established");
        }
    }

    static void detach(MinecraftServer server) {
        var session = active;
        if (session != null && session.server == server) {
            active = null;
        }
    }

    static void requireSupported(MinecraftServer server, long deadline) throws IOException {
        requireHealthy(server);
        var session = active;
        if (session != null && (session.loggerSubmitted.get() != session.loggerSettled.get()
                || !session.unopenedRecorders.isEmpty())) {
            throw new IOException("TIS has asynchronous file work whose outcome is not observed");
        }
    }

    static void requireHealthy(MinecraftServer server) throws IOException {
        if (!FabricLoader.getInstance().isModLoaded(ID)) {
            return;
        }
        var session = active;
        if (session == null || session.server != server) {
            throw new IOException("The loaded Carpet TIS Addition binary has no attested file owner");
        }
        String blocker = session.failure.get();
        if (blocker != null) {
            throw new IOException(blocker);
        }
    }

    /** Exact native queue has one worker and DiscardOldestPolicy. A newer success supersedes queued older requests. */
    public static Runnable observeLoggerTask(Runnable original) {
        var session = active;
        if (session == null) {
            return original;
        }
        if (!session.server.isSameThread()) {
            session.fail("TIS logger submission occurred outside the simulation order");
        }
        long sequence = session.loggerSubmitted.incrementAndGet();
        return () -> {
            try {
                try {
                    requireOutsideWorld(session, session.cwd.resolve(LOGGER));
                } catch (IOException | RuntimeException failure) {
                    session.fail("TIS logger output aliases a world or has an unresolved path");
                }
                original.run();
                session.loggerSettled.accumulateAndGet(sequence, Math::max);
            } catch (RuntimeException | Error failure) {
                session.fail("TIS persistent logger write did not finish");
                throw failure;
            }
        };
    }

    public static void nativeFailure(String operation) {
        var session = active;
        if (session != null) {
            session.fail("TIS native " + operation + " failed");
        }
    }

    public static void beginRecorder(Path path) {
        var session = active;
        if (session == null) {
            return;
        }
        Path absolute = path.toAbsolutePath().normalize();
        if (!session.server.isSameThread() || absolute.startsWith(session.world)
                || session.unopenedRecorders.size() >= 16 || !session.unopenedRecorders.add(absolute)) {
            session.fail("TIS lifetime recorder has an unowned world or unordered output");
        }
    }

    /** Runs on the existing TIS writer, before it creates an output stream. */
    public static void beforeRecorderOpen(Path path) {
        var session = active;
        if (session == null) {
            return;
        }
        try {
            requireOutsideWorld(session, path.toAbsolutePath().normalize());
        } catch (IOException | RuntimeException failure) {
            session.fail("TIS lifetime recorder output is inside the world or has an unresolved path");
        }
    }

    public static void recorderOpened(Path path) {
        var session = active;
        if (session != null && !session.unopenedRecorders.remove(path.toAbsolutePath().normalize())) {
            session.fail("TIS lifetime recorder opened an output without observing its start");
        }
    }

    private static void requireOutsideWorld(Session session, Path path) throws IOException {
        if (path.startsWith(session.world) || path.getRoot() == null) {
            throw new IOException("TIS process output falls within the world");
        }
        // Reject aliases even when only the parent exists and the native file is about to be created.
        Path member = path.getRoot();
        for (Path segment : path) {
            member = member.resolve(segment);
            if (Files.exists(member, LinkOption.NOFOLLOW_LINKS)
                    && !member.toRealPath().equals(member)) {
                throw new IOException("A TIS process output path is redirected");
            }
        }
    }
}
