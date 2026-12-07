package dev.roe.carpet.addition.checkpoint.storage.inventory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.function.BooleanSupplier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.storage.LevelResource;

/** The committed world roster of the embedded or pinned external inventory service. */
public final class InventoryRosterCut {
    public static final Path FILE = Path.of("command-gui-inventory-sync", "known-bots.json");
    public static final Path TEMP_FILE = FILE.resolveSibling("known-bots.json.tmp");
    private static final int LIMIT = 4 * 1024 * 1024;
    private static final ThreadLocal<Attempt> current = new ThreadLocal<>();
    private static MinecraftServer owner;
    private static Path roster;
    private static Path temporary;
    private static BooleanSupplier dirty;
    private static byte[] committed;
    private static long generation;
    private static boolean ready;
    private static boolean proven;
    private static boolean unsafe;
    private static boolean configUnproven;
    private static String failure;

    private InventoryRosterCut() {}

    public static synchronized void bind(MinecraftServer server, BooleanSupplier dirtyRoster) {
        if (!server.isDedicatedServer()) {
            return;
        }
        owner = server;
        Path world = absolute(server.getWorldPath(LevelResource.ROOT));
        roster = world.resolve(FILE);
        temporary = world.resolve(TEMP_FILE);
        dirty = dirtyRoster;
        generation++;
        committed = null;
        ready = false;
        proven = false;
        unsafe = !server.isSameThread();
        configUnproven = false;
        failure = "native startup has not accepted the roster";
    }

    public static synchronized void ready(MinecraftServer server) {
        if (owner == server && server.isSameThread()) {
            ready = true;
        }
    }

    public static synchronized void stop(MinecraftServer server) {
        if (owner == server) {
            ready = false;
        }
    }

    public static synchronized Attempt begin(MinecraftServer server, Path path, boolean load) {
        if (owner == null || server != owner) {
            return null;
        }
        proven = false;
        generation++;
        failure = load ? "native roster load did not finish" : "native roster save did not publish";
        if (!server.isSameThread() || !roster.equals(absolute(path)) || current.get() != null) {
            unsafe = true;
            failure = "native roster path, thread or transaction differs";
            return null;
        }
        Attempt attempt = new Attempt(server, load);
        if (load && !Files.notExists(temporary, LinkOption.NOFOLLOW_LINKS)) {
            attempt.unresolvedTemporary = true;
            failure = "an unpublished roster temporary file exists or is unreadable";
        }
        current.set(attempt);
        return attempt;
    }

    public static synchronized void provedMissing(Path path) {
        Attempt attempt = current.get();
        if (attempt != null && attempt.load && roster.equals(absolute(path))
                && Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) {
            attempt.observed = true;
        }
    }

    public static synchronized void observedRead(Path path, String text) {
        Attempt attempt = current.get();
        if (attempt != null && attempt.load && roster.equals(absolute(path))
                && Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
            attempt.observe(text);
        }
    }

    public static synchronized void observedWrite(Path path, CharSequence text) {
        Attempt attempt = current.get();
        if (attempt != null && !attempt.load && temporary.equals(absolute(path))) {
            attempt.observe(text);
        }
    }

    public static synchronized void published(Path from, Path to) {
        Attempt attempt = current.get();
        if (attempt != null && !attempt.load && temporary.equals(absolute(from))
                && roster.equals(absolute(to)) && Files.isRegularFile(to, LinkOption.NOFOLLOW_LINKS)
                && Files.notExists(from, LinkOption.NOFOLLOW_LINKS)) {
            attempt.published = true;
        }
    }

    public static synchronized void finish(Attempt attempt, boolean nativeSuccess) {
        if (attempt == null) {
            return;
        }
        if (current.get() != attempt || owner != attempt.server) {
            unsafe = true;
            failure = "native roster transaction completed out of order";
            return;
        }
        current.remove();
        if (nativeSuccess && attempt.observed && !attempt.unresolvedTemporary
                && (attempt.load || attempt.published)) {
            committed = attempt.bytes;
            proven = true;
        }
    }

    public static synchronized void configWriteFailed(MinecraftServer server) {
        if (owner == server) {
            proven = false;
            configUnproven = true;
            generation++;
        }
    }

    public static synchronized void configWriteSucceeded(MinecraftServer server) {
        if (owner == server) {
            configUnproven = false;
        }
    }

    /** Gets the supported generation at a main-thread staging boundary. No file I/O. */
    public static synchronized long stamp(MinecraftServer server) throws IOException {
        if (owner != server || !server.isSameThread() || !ready || unsafe || dirty == null) {
            throw new IOException("Inventory Sync native roster owner is unavailable");
        }
        if (configUnproven) {
            throw new IOException("Inventory Sync configuration write failed before the roster could be committed");
        }
        if (!proven || current.get() != null) {
            throw new IOException("Inventory Sync " + FILE + ": " + failure);
        }
        if (dirty.getAsBoolean()) {
            throw new IOException("Inventory Sync has unflushed roster changes");
        }
        return generation;
    }

    /** Returns a detached canonical file version. The temp path is confirmed absent for this version. */
    public static synchronized Snapshot capture(MinecraftServer server, long stagedGeneration) throws IOException {
        if (stamp(server) != stagedGeneration) {
            throw new IOException("Inventory Sync roster changed after staging began");
        }
        return new Snapshot(generation, committed);
    }

    public static synchronized Snapshot capture(MinecraftServer server) throws IOException {
        return capture(server, stamp(server));
    }

    private static Path absolute(Path path) {
        return path.toAbsolutePath().normalize();
    }

    public static final class Attempt {
        private final MinecraftServer server;
        private final boolean load;
        private byte[] bytes;
        private boolean observed;
        private boolean published;
        private boolean unresolvedTemporary;

        private Attempt(MinecraftServer server, boolean load) {
            this.server = server;
            this.load = load;
        }

        private void observe(CharSequence text) {
            if (text.length() > LIMIT) {
                return;
            }
            byte[] encoded = text.toString().getBytes(StandardCharsets.UTF_8);
            if (encoded.length <= LIMIT) {
                bytes = encoded;
                observed = true;
            }
        }
    }

    public static final class Snapshot {
        private final long generation;
        private final byte[] bytes;

        private Snapshot(long generation, byte[] bytes) {
            this.generation = generation;
            this.bytes = bytes;
        }

        public long generation() {
            return generation;
        }

        public boolean absent() {
            return bytes == null;
        }

        public byte[] bytes() {
            return bytes == null ? null : bytes.clone();
        }
    }
}
