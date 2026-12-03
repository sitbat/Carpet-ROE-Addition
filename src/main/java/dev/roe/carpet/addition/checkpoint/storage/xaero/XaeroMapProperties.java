package dev.roe.carpet.addition.checkpoint.storage.xaero;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.Arrays;
import java.util.Objects;
import java.util.Set;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.storage.LevelResource;

/** The saved map identity for the reviewed Xaero World Map dedicated-server build. */
public final class XaeroMapProperties {
    private static final String FILE = "xaeromap.txt";
    private static final int MAX_BYTES = 8192;
    private static volatile State active;

    private XaeroMapProperties() {}

    public interface NativeProperties {
        int getId();
    }

    /** Call on the server thread at loadLevel HEAD, before cold baseline capture and player world joins. */
    public static void attach(MinecraftServer server) {
        if (!server.isDedicatedServer() || !installed()) {
            return;
        }
        var world = absolute(server.getWorldPath(LevelResource.ROOT));
        var state = new State(server, world);
        active = state;
        try {
            XaeroDistribution.requireVerifiedHooks();
            var nativePath = absolute(server.getWorldPath(LevelResource.LEVEL_DATA_FILE)).resolveSibling(FILE);
            if (!nativePath.equals(state.file)) {
                throw problem("the native level.dat parent is not the selected world root");
            }
            state.rootIdentity = directoryIdentity(world);
            state.publish(state.readDisk());
        } catch (IOException | RuntimeException failure) {
            state.reject("startup: " + failure.getMessage());
        }
    }

    public static void detach(MinecraftServer server) {
        var state = active;
        if (state != null && state.server == server) {
            active = null;
        }
    }

    public static boolean installed() {
        return XaeroDistribution.installed();
    }

    public static boolean ownsWorldFile(Path file) {
        return Path.of(FILE).equals(file) && installed();
    }

    /** Blocked or missing tracked state must fail closed when installed() is true. */
    public static Lease prepare(MinecraftServer server) throws IOException {
        var owner = active;
        if (owner == null || owner.server != server) {
            throw problem("a verified loaded-world owner is unavailable");
        }
        var lease = new Lease(owner, owner.publication());
        validate(lease);
        return lease;
    }

    /** No filesystem access. Call during the game-thread cut. */
    public static Snapshot atCut(MinecraftServer server, Lease lease) throws IOException {
        if (!server.isSameThread() || lease.owner.server != server) {
            throw problem("the cut used the wrong server thread");
        }
        requireCurrent(lease);
        return new Snapshot(lease);
    }

    /** Run off-thread before asking for the cut and again after staging, before sealing/publishing. */
    public static void validate(Lease lease) throws IOException {
        requireWorker(lease);
        requireCurrent(lease);
        if (!lease.source.matches(lease.owner.readDisk())) {
            throw problem("the native file changed outside the tracked owner");
        }
        requireCurrent(lease);
    }

    private static void requireWorker(Lease lease) throws IOException {
        if (lease.owner.server.isSameThread()) {
            throw problem("physical validation and staging require a worker thread");
        }
    }

    private static void requireCurrent(Lease lease) throws IOException {
        if (active != lease.owner || lease.owner.publication() != lease.source) {
            throw problem("native ownership changed after preparation");
        }
    }

    public static final class Lease {
        private final State owner;
        private final Disk source;

        private Lease(State owner, Disk source) {
            this.owner = owner;
            this.source = source;
        }
    }

    public static final class Snapshot {
        private final Lease lease;

        private Snapshot(Lease lease) {
            this.lease = lease;
        }

        public boolean present() {
            return lease.source.bytes != null;
        }

        /** An overlay into this request's private materialized world only. */
        public void materialize(Path stageWorld) throws IOException {
            requireWorker(lease);
            var root = absolute(stageWorld);
            if (root.equals(lease.owner.world) || root.startsWith(lease.owner.world)
                    || lease.owner.world.startsWith(root)) {
                throw problem("overlay must target a private world distinct from the live world");
            }
            var identity = directoryIdentity(root);
            var destination = root.resolve(FILE);
            var existing = read(root, identity, destination);
            if (!present()) {
                if (existing.bytes != null) {
                    throw problem("the cold baseline contains an unowned map identity");
                }
                return;
            }
            if (Arrays.equals(existing.bytes, lease.source.bytes)) {
                return;
            }
            Path temporary = Files.createTempFile(root, "roe-xaero-", ".tmp");
            try {
                Files.write(temporary, lease.source.bytes, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
                requireDirectory(root, identity);
                Files.move(temporary, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                if (!Arrays.equals(read(root, identity, destination).bytes, lease.source.bytes)) {
                    throw problem("private overlay readback disagrees with the cut");
                }
            } finally {
                requireDirectory(root, identity);
                Files.deleteIfExists(temporary);
            }
        }
    }

    public static Mutation begin(Path path) {
        var owner = active;
        if (owner == null) {
            return new Mutation(null, null);
        }
        return owner.begin(path);
    }

    public static final class Mutation implements AutoCloseable {
        private final State owner;
        private final Disk before;
        private boolean resolved;

        private Mutation(State owner, Disk before) {
            this.owner = owner;
            this.before = before;
        }

        public void loaded(int id) {
            finish(id, false);
        }

        public void saved(int id) {
            finish(id, true);
        }

        private void finish(int id, boolean write) {
            if (owner == null) {
                return;
            }
            try {
                var now = owner.readDisk();
                if (write) {
                    var encoded = ("id:" + id).getBytes(StandardCharsets.UTF_8);
                    if (!Arrays.equals(encoded, now.bytes)) {
                        throw problem("native write did not produce the expected id");
                    }
                    owner.publish(now);
                } else if (now.id == null || now.id != id || !before.matches(now)) {
                    throw problem("native load disagrees with the physical identity");
                }
                resolved = true;
            } catch (IOException | RuntimeException failure) {
                owner.reject((write ? "native write: " : "native load: ") + failure.getMessage());
            }
        }

        public void loadFailed(Throwable failure) {
            if (owner == null || !(failure instanceof FileNotFoundException) || before.bytes != null) {
                return;
            }
            try {
                // This is the one normal load failure. The pinned caller will immediately attempt a save.
                resolved = before.matches(owner.readDisk());
            } catch (IOException | RuntimeException checkFailure) {
                owner.reject("native missing-file check: " + checkFailure.getMessage());
            }
        }

        @Override
        public void close() {
            if (owner != null) {
                owner.end(resolved);
            }
        }
    }

    private static final class State {
        final MinecraftServer server;
        final Path world;
        final Path file;
        private Identity rootIdentity;
        private Disk current;
        private boolean inFlight;
        private String blocker;

        State(MinecraftServer server, Path world) {
            this.server = server;
            this.world = world;
            this.file = world.resolve(FILE);
        }

        synchronized void reject(String failure) {
            if (blocker == null) {
                blocker = failure;
            }
        }

        synchronized void publish(Disk disk) {
            current = disk;
        }

        synchronized Disk publication() throws IOException {
            if (blocker != null) {
                throw problem(blocker);
            }
            if (inFlight || current == null) {
                throw problem("the native owner is busy or unavailable");
            }
            return current;
        }

        Disk readDisk() throws IOException {
            return read(world, rootIdentity, file);
        }

        synchronized Mutation begin(Path path) {
            if (blocker != null) {
                return new Mutation(null, null);
            }
            if (!file.equals(absolute(path)) || !server.isSameThread() || inFlight || current == null) {
                reject("unexpected native writer path, thread or overlapping operation");
                return new Mutation(null, null);
            }
            try {
                if (!current.matches(readDisk())) {
                    throw problem("the native file changed outside the tracked owner");
                }
            } catch (IOException | RuntimeException failure) {
                reject(failure.getMessage());
                return new Mutation(null, null);
            }
            inFlight = true;
            return new Mutation(this, current);
        }

        synchronized void end(boolean resolved) {
            if (!resolved) {
                reject("native persistence did not complete successfully");
            }
            inFlight = false;
        }
    }

    private record Identity(Object key, FileTime creation) {
        Identity(BasicFileAttributes attributes) {
            this(attributes.fileKey(), attributes.creationTime());
        }
    }

    private record Disk(byte[] bytes, Integer id, Identity identity, FileTime modified) {
        boolean matches(Disk other) {
            return Arrays.equals(bytes, other.bytes) && Objects.equals(identity, other.identity)
                    && Objects.equals(modified, other.modified);
        }
    }

    private static Disk read(Path root, Identity rootIdentity, Path file) throws IOException {
        requireDirectory(root, rootIdentity);
        BasicFileAttributes before;
        try {
            before = attributes(file);
        } catch (NoSuchFileException absent) {
            requireDirectory(root, rootIdentity);
            return new Disk(null, null, null, null);
        }
        if (!before.isRegularFile() || before.size() > MAX_BYTES || !file.equals(file.toRealPath())) {
            throw problem("map identity is not a bounded physical regular file");
        }
        var buffer = ByteBuffer.allocate(MAX_BYTES + 1);
        try (var channel = Files.newByteChannel(file, Set.of(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS))) {
            while (buffer.hasRemaining() && channel.read(buffer) > 0) {}
        }
        var after = attributes(file);
        requireDirectory(root, rootIdentity);
        var identity = new Identity(before);
        if (!after.isRegularFile() || !file.equals(file.toRealPath()) || !identity.equals(new Identity(after))
                || !before.lastModifiedTime().equals(after.lastModifiedTime())
                || before.size() != after.size() || before.size() != buffer.position()) {
            throw problem("map identity changed during its physical read");
        }
        var bytes = Arrays.copyOf(buffer.array(), buffer.position());
        return new Disk(bytes, parseId(bytes), identity, after.lastModifiedTime());
    }

    private static int parseId(byte[] bytes) throws IOException {
        String text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
        Integer id = null;
        for (var line : text.split("\\r\\n|\\r|\\n")) {
            if (line.startsWith("id:")) {
                if (id != null) {
                    throw problem("map identity has multiple id rows");
                }
                try {
                    id = Integer.parseInt(line.substring(3));
                } catch (NumberFormatException malformed) {
                    throw problem("map identity has an invalid id row");
                }
            } else if (line.equals("id")) {
                throw problem("map identity has an incomplete id row");
            }
        }
        if (id == null) {
            throw problem("map identity has no persisted id");
        }
        return id;
    }

    private static Identity directoryIdentity(Path path) throws IOException {
        var attributes = attributes(path);
        if (!attributes.isDirectory() || !path.equals(path.toRealPath())) {
            throw problem("world directory was redirected");
        }
        return new Identity(attributes);
    }

    private static void requireDirectory(Path root, Identity expected) throws IOException {
        if (!directoryIdentity(root).equals(expected)) {
            throw problem("world directory ownership changed");
        }
    }

    private static BasicFileAttributes attributes(Path path) throws IOException {
        return Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
    }

    private static Path absolute(Path path) {
        return path.toAbsolutePath().normalize();
    }

    private static IOException problem(String reason) {
        return new IOException("Xaero map identity: " + reason);
    }
}
