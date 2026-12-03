package dev.roe.carpet.addition.checkpoint.storage;

import com.mojang.logging.LogUtils;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.function.BooleanSupplier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.storage.LevelResource;
import org.slf4j.Logger;

/** Keeps one offline baseline alive until the last worker using it has finished. */
public final class FixedC2meBaseline {
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final Path BASELINES = Path.of("roe-native-baselines");
    private static Session current;

    private FixedC2meBaseline() {}

    public interface StorageLock {
        boolean roe$ownsSessionLock();
    }

    private static final class Session {
        private final MinecraftServer server;
        private final SealedWorldBaseline baseline;
        private final Throwable failure;
        private int users;
        private boolean retired;

        Session(MinecraftServer server, SealedWorldBaseline baseline, Throwable failure) {
            this.server = server;
            this.baseline = baseline;
            this.failure = failure;
        }
    }

    public static final class Lease implements AutoCloseable {
        private final Session session;
        private boolean closed;

        private Lease(Session session) {
            this.session = session;
        }

        public SealedWorldBaseline baseline() {
            return session.baseline;
        }

        @Override
        public void close() {
            release(this);
        }
    }

    public static boolean enabled() {
        return FixedC2meDistribution.nativeBackupRequested();
    }

    public static void attach(MinecraftServer server, BooleanSupplier ownsLock) {
        if (!enabled() || !FixedC2meDistribution.enabled() || !server.isDedicatedServer()) {
            return;
        }

        long started = System.nanoTime();
        try {
            Path world = server.getWorldPath(LevelResource.ROOT).toAbsolutePath().normalize();
            Path cwd = Path.of("").toAbsolutePath().normalize();
            if (!cwd.equals(world.getParent()) || !server.isSameThread()
                    || server.getAllLevels().iterator().hasNext() || !ownsLock.getAsBoolean()) {
                throw new IOException("The fixed C2ME baseline requires the locked, unopened top-level world");
            }
            var baselineRoot = Files.createDirectories(cwd.resolve(BASELINES));
            var baseline = SealedWorldBaseline.capture(world, baselineRoot, ownsLock);
            synchronized (FixedC2meBaseline.class) {
                current = new Session(server, baseline, null);
            }
            LOGGER.info("Captured the fixed C2ME startup baseline in {} ms", (System.nanoTime() - started) / 1_000_000L);
        } catch (IOException | RuntimeException failure) {
            synchronized (FixedC2meBaseline.class) {
                current = new Session(server, null, failure);
            }
            LOGGER.warn("The fixed C2ME backup baseline could not be established", failure);
        }
    }

    public static synchronized Lease open(MinecraftServer server) throws IOException {
        if (current == null || current.server != server || current.retired) {
            throw new IOException("The fixed C2ME startup baseline is unavailable");
        }
        if (current.baseline == null) {
            throw new IOException("The fixed C2ME startup baseline failed", current.failure);
        }
        current.users++;
        return new Lease(current);
    }

    public static synchronized void detach(MinecraftServer server) {
        if (current == null || current.server != server) {
            return;
        }
        var session = current;
        current = null;
        session.retired = true;
        if (session.users == 0) {
            closeBaseline(session.baseline);
        }
    }

    private static synchronized void release(Lease lease) {
        if (!lease.closed) {
            lease.closed = true;
            var session = lease.session;
            session.users--;
            if (session.retired && session.users == 0) {
                closeBaseline(session.baseline);
            }
        }
    }

    private static void closeBaseline(SealedWorldBaseline baseline) {
        if (baseline != null) {
            try {
                baseline.close();
            } catch (IOException failure) {
                LOGGER.warn("Could not remove the owned fixed C2ME startup baseline", failure);
            }
        }
    }
}
