package dev.roe.carpet.addition.checkpoint.storage;

import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.storage.LevelResource;

/** Disk state of the pinned IgnY managers that load and save world-relative JSON. */
public final class FixedIgnyWorldFiles {
    static final String MOD_ID = "carpet-igny-addition";
    private static final String VERSION = "1.21.1";
    private static final String SHA256 = "b31e91dfa5785e75531214721b79408d22e1278848372157abdc8fd26599d808";
    private static final int MAX_FILE_BYTES = 1 << 20;
    private static final Path DIRECTORY = Path.of(MOD_ID);
    private static final Set<String> FILE_NAMES = Set.of(
            "custom_item_max_stack_size.json", "custom_player_pickup.json", "rule_changes.json");
    private static final LinkOption NO_LINKS = LinkOption.NOFOLLOW_LINKS;
    private static volatile Session active;

    private FixedIgnyWorldFiles() {}

    private static final class Attested {
        static final boolean MATCHES = FabricLoader.getInstance().getModContainer(MOD_ID)
                .filter(mod -> mod.getContainingMod().isEmpty())
                .filter(mod -> VERSION.equals(mod.getMetadata().getVersion().getFriendlyString()))
                .map(mod -> FixedC2meDistribution.verifyJar(mod, SHA256)).orElse(false);
    }

    private static final class Session {
        final MinecraftServer server;
        long revision;
        int writers;

        Session(MinecraftServer server) {
            this.server = server;
        }

        synchronized long idleRevision() throws IOException {
            if (writers != 0 || active != this) {
                throw new IOException("The IgnY world-file writer is in flight");
            }
            return revision;
        }
    }

    public static boolean available() {
        return Attested.MATCHES;
    }

    static void attach(MinecraftServer server) {
        if (available()) {
            active = new Session(server);
        }
    }

    static void detach(MinecraftServer server) {
        var session = active;
        if (session != null && session.server == server) {
            active = null;
        }
    }

    static boolean owns(Path path) {
        return available() && path.getNameCount() == 2 && path.startsWith(DIRECTORY)
                && FILE_NAMES.contains(path.getFileName().toString());
    }

    @FunctionalInterface
    public interface OperationGuard extends AutoCloseable {
        @Override void close();
    }

    public static OperationGuard beginNativeOperation() {
        var session = active;
        if (session == null) {
            return null;
        }
        synchronized (session) {
            session.revision++;
            session.writers++;
        }
        return () -> {
            synchronized (session) {
                session.writers--;
                session.revision++;
            }
        };
    }

    public static final class Prepared {
        private final Session session;
        private final long revision;
        private final NativeModFiles.Overlay overlay;

        private Prepared(Session session, long revision, NativeModFiles.Overlay overlay) {
            this.session = session;
            this.revision = revision;
            this.overlay = overlay;
        }
    }

    public static Prepared prepare(MinecraftServer server, long deadline, BooleanSupplier eligible)
            throws IOException {
        var session = active;
        if (session == null || session.server != server) {
            throw new IOException("The IgnY world-file owner is unavailable");
        }
        long revision = session.idleRevision();
        var files = new HashMap<Path, byte[]>();
        var missing = new HashSet<Path>();
        for (String file : FILE_NAMES) {
            missing.add(DIRECTORY.resolve(file));
        }
        Path directory = server.getWorldPath(LevelResource.ROOT).toAbsolutePath().normalize().resolve(DIRECTORY);
        if (!Files.notExists(directory, NO_LINKS)) {
            if (!Files.isDirectory(directory, NO_LINKS) || !directory.toRealPath().equals(directory)) {
                throw new IOException("The IgnY world-file directory is linked or unavailable");
            }
            try (var children = Files.newDirectoryStream(directory)) {
                for (Path file : children) {
                    NativeCutDeadline.require(deadline, "IgnY world-file preparation");
                    if (!eligible.getAsBoolean()) {
                        throw new IOException("IgnY world-file preparation was cancelled");
                    }
                    Path relative = DIRECTORY.resolve(file.getFileName());
                    if (!missing.remove(relative) || !owns(relative)) {
                        throw new IOException("The IgnY directory contains an unreviewed file: " + relative);
                    }
                    files.put(relative, readJson(file));
                }
            }
        }
        var prepared = new Prepared(session, revision, new NativeModFiles.Overlay(files, missing));
        requireCurrent(server, prepared);
        return prepared;
    }

    static NativeModFiles.Overlay atCut(MinecraftServer server, Prepared prepared) throws IOException {
        requireCurrent(server, prepared);
        return prepared.overlay;
    }

    public static void requireCurrent(MinecraftServer server, Prepared prepared) throws IOException {
        if (prepared == null || prepared.session.server != server
                || prepared.session.idleRevision() != prepared.revision) {
            throw new IOException("IgnY world files changed while the backup was prepared");
        }
    }

    private static byte[] readJson(Path path) throws IOException {
        try {
            var before = Files.readAttributes(path, BasicFileAttributes.class, NO_LINKS);
            if (!before.isRegularFile() || before.size() > MAX_FILE_BYTES) {
                throw new IOException("An IgnY world file is not regular or exceeds its size limit: " + path.getFileName());
            }
            byte[] bytes;
            try (var input = Files.newInputStream(path, NO_LINKS)) {
                bytes = input.readNBytes(MAX_FILE_BYTES + 1);
            }
            var after = Files.readAttributes(path, BasicFileAttributes.class, NO_LINKS);
            if (bytes.length != before.size() || after.size() != before.size()
                    || !after.lastModifiedTime().equals(before.lastModifiedTime())
                    || !java.util.Objects.equals(after.fileKey(), before.fileKey()) || !after.isRegularFile()) {
                throw new IOException("An IgnY world file changed while being read: " + path.getFileName());
            }
            var text = StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString();
            var parsed = JsonParser.parseString(text);
            if (!parsed.isJsonObject() && !parsed.isJsonArray()) {
                throw new IOException("An IgnY world file has an invalid JSON root: " + path.getFileName());
            }
            return bytes;
        } catch (JsonParseException | NoSuchFileException failure) {
            throw new IOException("An IgnY world file is invalid or changed: " + path.getFileName(), failure);
        }
    }
}
