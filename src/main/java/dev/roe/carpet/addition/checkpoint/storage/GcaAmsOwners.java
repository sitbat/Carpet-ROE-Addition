package dev.roe.carpet.addition.checkpoint.storage;

import com.google.gson.JsonParser;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.storage.LevelResource;

/** Keeps native mutable owners tied to the current boot and contributes immutable world-relative bytes. */
public final class GcaAmsOwners {
    static final Path GCA_DIRECTORY = Path.of("serverconfig", "guglecarpetaddition");
    static final Path AMS_DIRECTORY = Path.of("carpetamsaddition");
    public static final String AMS_BLOCK_LOADER = "block_chunkloader.json";
    public static final String AMS_LOCATION_TAGS = "location_tags.json";
    public static final String AMS_WELCOME = "welcomeMessage.json";
    static final int MAX_FILE_BYTES = 1 << 20;
    private static final int MAX_OVERLAY_BYTES = 4 << 20;
    private static final Set<String> AMS_TEMPLATES = Set.of("custom_anti_fire_items.json",
            "custom_block_blast_resistance.json", "custom_block_hardness.json",
            "custom_command_permission_level.json", "custom_movable_block.json", "leader.json");
    private static final Set<String> AMS_FILES = Set.of(AMS_BLOCK_LOADER, AMS_LOCATION_TAGS, AMS_WELCOME,
            "custom_anti_fire_items.json", "custom_block_blast_resistance.json", "custom_block_hardness.json",
            "custom_command_permission_level.json", "custom_movable_block.json", "leader.json");
    private static final long MAX_WELCOME_SIZE = MAX_FILE_BYTES;
    private static volatile Session current;

    private GcaAmsOwners() {}

    public static boolean owns(Path worldRelative) {
        var parent = worldRelative.getParent();
        String name = worldRelative.getFileName().toString();
        return GCA_DIRECTORY.equals(parent) && GcaAmsDistribution.verifiedGca() && gcaName(name)
                || AMS_DIRECTORY.equals(parent) && GcaAmsDistribution.verifiedAms() && AMS_FILES.contains(name);
    }

    private record FileVersion(byte[] bytes) {}

    private static final class Session {
        private final MinecraftServer server;
        private final Path root;
        private final Map<String, FileVersion> ams = new LinkedHashMap<>();
        private final AtomicReference<String> failure = new AtomicReference<>();
        private final AtomicInteger inFlight = new AtomicInteger();
        private boolean locationAttached;

        private Session(MinecraftServer server) {
            this.server = server;
            this.root = absolute(server.getWorldPath(LevelResource.ROOT));
        }

        private void fail(String reason) {
            failure.compareAndSet(null, reason);
        }
    }

    public static void attach(MinecraftServer server) {
        if (!server.isDedicatedServer() || !FixedC2meDistribution.enabled()) {
            return;
        }
        var previous = current;
        if (previous != null && previous.server == server) {
            return;
        }
        var session = new Session(server);
        current = session;
        if (!server.isSameThread()) {
            session.fail("GCA and AMS owners initialized off the game thread");
            return;
        }
        if (GcaAmsDistribution.verifiedAms()) {
            // This settings file is read lazily on join; validate any boot input directly against
            // the native reader's JSON contract. All later native accesses pass the same observer.
            byte[] bytes;
            var path = session.root.resolve(AMS_DIRECTORY).resolve(AMS_WELCOME);
            try {
                var parent = path.getParent();
                if (Files.exists(parent, LinkOption.NOFOLLOW_LINKS)
                        && !Files.isDirectory(parent, LinkOption.NOFOLLOW_LINKS)) {
                    throw new IOException("AMS world configuration parent is not a real directory");
                }
                try (InputStream input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
                    bytes = input.readNBytes((int) MAX_WELCOME_SIZE + 1);
                } catch (NoSuchFileException missing) {
                    if (!Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) {
                        throw missing;
                    }
                    bytes = null;
                }
                if (bytes != null) {
                    validateWelcome(bytes);
                }
                session.ams.put(AMS_WELCOME, new FileVersion(bytes));
            } catch (IOException | RuntimeException error) {
                session.fail("AMS welcome configuration boot input could not be verified");
            }
        }
    }

    public static void detach(MinecraftServer server) {
        var session = current;
        if (session != null && session.server == server) {
            current = null;
        }
    }

    public static void requireSupported(MinecraftServer server, long deadline) throws IOException {
        var session = requireSession(server);
        if (!server.isSameThread()) {
            throw new IOException("GCA and AMS owner selection requires the game thread");
        }
        requireDeadline(deadline);
        if (GcaAmsDistribution.hasGca() && !GcaAmsDistribution.verifiedGca()) {
            throw new IOException("Unverified GCA distribution");
        }
        if (GcaAmsDistribution.hasAms() && !GcaAmsDistribution.verifiedAms()) {
            throw new IOException("Unverified AMS distribution");
        }
        if (GcaAmsDistribution.verifiedAms()) {
            requireAmsVersions(session);
        }
    }

    public static void requireHealthy(MinecraftServer server) throws IOException {
        requireSession(server);
    }

    public static NativeModFiles.Overlay capture(MinecraftServer server, Set<UUID> checkpointActors,
                                                  boolean checkpoint, long deadline) throws IOException {
        requireSupported(server, deadline);
        var session = requireSession(server);
        var files = new LinkedHashMap<Path, byte[]>();
        var absent = new LinkedHashSet<Path>();
        if (GcaAmsDistribution.verifiedGca()) {
            GcaNativeFiles.capture(server, checkpointActors, checkpoint, deadline, files);
        }
        if (GcaAmsDistribution.verifiedAms()) {
            for (String name : AMS_FILES) {
                requireDeadline(deadline);
                var path = AMS_DIRECTORY.resolve(name);
                var version = session.ams.get(name);
                if (version.bytes() == null) {
                    absent.add(path);
                } else {
                    files.put(path, version.bytes());
                }
            }
        }
        if (files.values().stream().mapToLong(bytes -> bytes.length).sum() > MAX_OVERLAY_BYTES) {
            throw new IOException("GCA and AMS retained file budget exceeded");
        }
        requireDeadline(deadline);
        requireHealthy(server);
        return new NativeModFiles.Overlay(files, absent);
    }

    private static Session requireSession(MinecraftServer server) throws IOException {
        var session = current;
        if (session == null || session.server != server) {
            throw new IOException("GCA and AMS owners did not bind before world initialization");
        }
        var failure = session.failure.get();
        if (failure != null) {
            throw new IOException(failure);
        }
        if (session.inFlight.get() != 0) {
            throw new IOException("A GCA or AMS native world-file operation remains unresolved");
        }
        return session;
    }

    private static void requireAmsVersions(Session session) throws IOException {
        for (String name : AMS_FILES) {
            if (!session.ams.containsKey(name)) {
                throw new IOException("No verified AMS native version for " + name);
            }
        }
        if (!session.locationAttached) {
            throw new IOException("AMS location tag native manager did not finish loading");
        }
        AmsLocationTagsGuard.requireQuiescent(session.server);
    }

    static void requireDeadline(long deadline) throws IOException {
        if (System.nanoTime() - deadline >= 0) {
            throw new IOException("GCA and AMS file selection exceeded the time budget");
        }
    }

    public static boolean gcaName(String filename) {
        return GcaNativeFiles.tracks(filename);
    }

    public static void gcaThread(MinecraftServer server, String filename) {
        var session = current;
        if (session != null && session.server == server && !server.isSameThread() && gcaName(filename)) {
            session.fail("Off-thread GCA mutation: " + filename);
        }
    }

    public static NativeOperation beginGca(MinecraftServer server, String filename) {
        var session = current;
        return session == null || session.server != server || !gcaName(filename)
                ? null : new NativeOperation(session, filename, false);
    }

    public static NativeOperation beginAmsTemplate(Path file) {
        return AMS_TEMPLATES.contains(file.getFileName().toString()) ? beginAms(file) : null;
    }

    public static NativeOperation beginAms(Path file) {
        var session = current;
        if (session == null || !GcaAmsDistribution.verifiedAms()) {
            return null;
        }
        var path = absolute(file);
        String name = path.getFileName().toString();
        if (!path.getParent().equals(session.root.resolve(AMS_DIRECTORY)) || !AMS_FILES.contains(name)) {
            session.fail("AMS world-file path has no reviewed native owner");
            return null;
        }
        return new NativeOperation(session, name, true);
    }

    public static void locationManagerAttached(MinecraftServer server, boolean available) {
        var session = current;
        if (session != null && session.server == server) {
            if (!available || !server.isSameThread()) {
                session.fail("AMS native location tag manager load failed");
                return;
            }
            session.locationAttached = true;
        }
    }

    public static void offThreadLocationMutation(MinecraftServer server) {
        var session = current;
        if (session != null && session.server == server) {
            session.fail("Off-thread AMS location tag index mutation");
        }
    }

    public static final class NativeOperation {
        private final Session owner;
        private final String name;
        private final boolean ams;
        private final boolean onGameThread;
        private boolean completed;

        private NativeOperation(Session owner, String name, boolean ams) {
            this.owner = owner;
            this.name = name;
            this.ams = ams;
            this.onGameThread = owner.server.isSameThread();
            owner.inFlight.incrementAndGet();
            if (!onGameThread) {
                owner.fail("Off-thread native world-file operation: " + name);
            }
        }

        public void completeGca(boolean success) {
            finish(success);
        }

        public void completeAms(byte[] bytes) {
            boolean usable = onGameThread && (bytes == null || bytes.length <= MAX_FILE_BYTES);
            if (ams && usable) {
                owner.ams.put(name, new FileVersion(bytes == null ? null : bytes.clone()));
            }
            finish(usable);
        }

        public void confirmAmsWelcome(byte[] bytes) {
            try {
                validateWelcome(bytes);
                completeAms(bytes);
            } catch (IOException | RuntimeException invalidInput) {
                fail();
            }
        }

        public void fail() {
            finish(false);
        }

        private void finish(boolean success) {
            if (completed) {
                owner.fail("Native world-file operation completed twice: " + name);
                return;
            }
            completed = true;
            if (!success) {
                owner.fail("Native world-file operation failed: " + name);
            }
            owner.inFlight.decrementAndGet();
        }
    }

    private static void validateWelcome(byte[] bytes) throws IOException {
        if (bytes.length > MAX_WELCOME_SIZE) {
            throw new IOException("AMS welcome configuration byte budget exceeded");
        }
        var message = JsonParser.parseString(new String(bytes, StandardCharsets.UTF_8))
                .getAsJsonObject().get("welcomeMessage");
        if (message == null || message.isJsonNull()) {
            throw new IOException("Missing native AMS welcome message");
        }
        if (message.isJsonArray()) {
            for (var line : message.getAsJsonArray()) {
                line.getAsString();
            }
        } else {
            message.getAsString();
        }
    }

    private static Path absolute(Path path) {
        return path.toAbsolutePath().normalize();
    }
}
