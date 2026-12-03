package dev.roe.carpet.addition.checkpoint.storage;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Collection;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.BooleanSupplier;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.storage.LevelResource;

/** Owns only the committed placement index, world configuration, and referenced Syncmatica blueprints. */
public final class FixedSyncmatica {
    private static final String VERSION = "0.3.20";
    private static final String JAR_SHA256 = "ec1f272c1f640d9d9c161f9969cfddafae94e705679b22c0f767a9ea256f20b4";
    private static final String PREFIX = "ch.endte.syncmatica.";
    private static final String INDEX = "placements.json";
    private static final Path ARCHIVE = Path.of("data", "roe-syncmatica-files");
    private static final Set<String> METADATA = Set.of(INDEX, "config.json", "placements.json.bak", "placements.json.old");
    private static final int MAX_ENTRIES = 8192;
    private static final int MAX_TRANSFER_STATES = MAX_ENTRIES * 2;
    private static final int MAX_METADATA_BYTES = 4 << 20;
    private static final long MAX_BLUEPRINT_BYTES = 4L << 30;
    private static final ReentrantReadWriteLock ACCESS = new ReentrantReadWriteLock();
    private static long generation;
    private static Object indexOwner;
    private static String indexCandidate;

    private FixedSyncmatica() {}

    /** Marks the exact Syncmatica objects protected by the required mixins. */
    public interface Guarded {}

    public static boolean installed() {
        return FabricLoader.getInstance().isModLoaded("syncmatica");
    }

    public static boolean supportedJar() {
        return Distribution.VERIFIED;
    }

    static boolean ownsWorldFile(Path path) {
        return path.getNameCount() == 2 && path.getName(0).toString().equals("syncmatica")
                && METADATA.contains(path.getFileName().toString()) && supportedJar();
    }

    private static class Distribution {
        static final boolean VERIFIED = verifyJar();
    }

    public static void beginMutation() {
        boolean outer = !ACCESS.isWriteLockedByCurrentThread();
        ACCESS.writeLock().lock();
        if (outer) {
            generation++;
        }
    }

    public static void endMutation() {
        ACCESS.writeLock().unlock();
    }

    public static void invalidateIndex(Object manager) {
        indexOwner = manager;
        indexCandidate = null;
    }

    public static void recordEncodedIndex(Object manager, String encoded) {
        indexOwner = manager;
        indexCandidate = encoded;
    }

    /** Seed once during native startup. Subsequent saves reuse the original serializer's output. */
    public static void initializeIndex(Object manager) {
        try {
            var all = (Collection<?>) call(manager, "getAll");
            if (all.size() > MAX_ENTRIES) {
                invalidateIndex(manager);
                return;
            }
            var placements = new JsonArray();
            for (Object placement : all) {
                placements.add((JsonObject) call(placement, "toJson"));
            }
            var root = new JsonObject();
            root.add("placements", placements);
            recordEncodedIndex(manager, root.toString());
        } catch (ReflectiveOperationException | RuntimeException failed) {
            invalidateIndex(manager);
        }
    }

    /** Runs on a backup worker. The returned files have no link to the live Syncmatica library. */
    public static Prepared prepare(MinecraftServer server, long deadline, BooleanSupplier eligible) throws IOException {
        if (!installed()) {
            return null;
        }
        if (!supportedJar() || !server.isDedicatedServer() || server.isSameThread()) {
            throw new IOException("Syncmatica capture requires the guarded server 0.3.20 build and a preparation worker");
        }
        Snapshot before = index(server, deadline, eligible);
        Path cache = null;
        try {
            Path cacheRoot = before.library().getParent().resolve("roe-syncmatica-pins");
            Files.createDirectories(cacheRoot);
            physicalDirectory(cacheRoot);
            cache = Files.createTempDirectory(cacheRoot, "point-");
            var metadata = readMetadata(before, deadline, eligible);
            var files = new TreeMap<String, Blob>();
            long total = 0;
            for (String name : before.fileNames()) {
                Path source = before.library().resolve(name);
                var old = physicalFile(source);
                total = Math.addExact(total, old.size());
                if (total > MAX_BLUEPRINT_BYTES) {
                    throw new IOException("The referenced Syncmatica library exceeds the capture budget");
                }
                Path pin = cache.resolve(name);
                Blob blob = copy(source, pin, old.size(), deadline, eligible);
                requireStable(old, physicalFile(source), source);
                if (!name.equals(blob.nativeId() + ".litematic")) {
                    throw new IOException("Syncmatica blueprint content disagrees with its native reference: " + name);
                }
                files.put(name, blob);
            }
            requireSameGeneration(before, server, deadline, eligible);
            var result = new Prepared(before, metadata, files, cache);
            cache = null;
            return result;
        } finally {
            if (cache != null) {
                deletePrivateCache(cache);
            }
        }
    }

    /** Runs at the cut. No filesystem access or traversal of historical exchanges. */
    public static void atCut(MinecraftServer server, Prepared prepared, long deadline) throws IOException {
        if (!installed()) {
            if (prepared != null) {
                throw new IOException("Unexpected Syncmatica preparation");
            }
            return;
        }
        if (prepared == null || !server.isSameThread() || prepared.closed.get()) {
            throw new IOException("No eligible prepared Syncmatica generation at the server cut");
        }
        requireSameGeneration(prepared.source, server, deadline, () -> true);
        if (!prepared.cut.compareAndSet(false, true)) {
            throw new IOException("The prepared Syncmatica generation was already selected");
        }
    }

    private static Snapshot index(MinecraftServer server, long deadline, BooleanSupplier eligible) throws IOException {
        Header header = indexHeader(server, deadline, eligible);
        try {
            var placements = JsonParser.parseString(header.encodedIndex()).getAsJsonObject().getAsJsonArray("placements");
            var byId = decodePlacements(placements);
            var references = new TreeSet<String>();
            for (var placement : byId.values()) {
                requireEligible(deadline, eligible);
                references.add(canonicalUuid(placement.get("hash").getAsString(), true) + ".litematic");
            }
            return new Snapshot(server, header.generation(), header.metadata(), header.library(), placements, byId,
                    references, header.readLockNanos());
        } catch (RuntimeException invalid) {
            throw new IOException("Malformed candidate Syncmatica placement index", invalid);
        }
    }

    private static Header indexHeader(MinecraftServer server, long deadline, BooleanSupplier eligible) throws IOException {
        enterRead();
        long started = System.nanoTime();
        try {
            requireEligible(deadline, eligible);
            Class<?> api = Class.forName(PREFIX + "Syncmatica");
            var id = (Identifier) api.getField("SERVER_CONTEXT").get(null);
            var context = api.getMethod("getContext", Identifier.class).invoke(null, id);
            if (!(context instanceof Guarded) || !(Boolean) call(context, "isServer") || !(Boolean) call(context, "isStarted")) {
                throw new IOException("No guarded live Syncmatica server context");
            }
            var manager = call(context, "getSyncmaticManager");
            var communication = call(context, "getCommunicationManager");
            if (!(manager instanceof Guarded) || manager != indexOwner || indexCandidate == null
                    || !(communication instanceof Guarded)
                    || !call(context, "getFileStorage").getClass().getName().equals(PREFIX + "data.FileStorage")) {
                throw new IOException("Unexpected Syncmatica index, transfer manager, or storage implementation");
            }
            var downloads = mapField(communication, PREFIX + "communication.CommunicationManager", "downloadState");
            if (downloads.size() > MAX_TRANSFER_STATES) {
                throw new IOException("Syncmatica transfer state exceeds the capture limit");
            }
            if (downloads.containsValue(true)
                    || !mapField(communication, PREFIX + "communication.CommunicationManager", "modifyState").isEmpty()
                    || !mapField(communication, PREFIX + "communication.ServerCommunicationManager", "downloadingFile").isEmpty()) {
                throw new IOException("Syncmatica has an unfinished upload or placement edit");
            }
            var world = server.getWorldPath(LevelResource.ROOT).toAbsolutePath().normalize();
            var metadata = ((Path) call(context, "getConfigFolder")).toAbsolutePath().normalize();
            var library = ((Path) call(context, "getLitematicFolder")).toAbsolutePath().normalize();
            var game = FabricLoader.getInstance().getGameDir().toAbsolutePath().normalize();
            if (!metadata.equals(world.resolve("syncmatica")) || !library.equals(game.resolve("syncmatics"))
                    || !game.equals(world.getParent())) {
                throw new IOException("Syncmatica paths differ from the reviewed world and shared library layout");
            }
            if (indexCandidate.length() > MAX_METADATA_BYTES) {
                throw new IOException("The candidate Syncmatica index exceeds the metadata limit");
            }
            return new Header(generation, metadata, library, indexCandidate, System.nanoTime() - started);
        } catch (ReflectiveOperationException | RuntimeException failure) {
            throw new IOException("Unable to inspect the fixed Syncmatica commit state", failure);
        } finally {
            ACCESS.readLock().unlock();
        }
    }

    private static void requireSameGeneration(Snapshot source, MinecraftServer server, long deadline,
                                              BooleanSupplier eligible) throws IOException {
        enterRead();
        try {
            requireEligible(deadline, eligible);
            if (source.server() != server || !server.isRunning() || source.generation() != generation) {
                throw new IOException("The Syncmatica committed generation changed before the backup cut");
            }
        } finally {
            ACCESS.readLock().unlock();
        }
    }

    private static void enterRead() throws IOException {
        if (ACCESS.isWriteLockedByCurrentThread() || !ACCESS.readLock().tryLock()) {
            throw new IOException("A Syncmatica commit is in progress");
        }
    }

    private static Map<String, byte[]> readMetadata(Snapshot source, long deadline, BooleanSupplier eligible) throws IOException {
        physicalDirectory(source.metadata());
        physicalDirectory(source.library());
        var files = new TreeMap<String, byte[]>();
        try (var stream = Files.newDirectoryStream(source.metadata())) {
            for (Path file : stream) {
                requireEligible(deadline, eligible);
                String name = file.getFileName().toString();
                if (!METADATA.contains(name)) {
                    throw new IOException("Syncmatica has uncommitted or unowned world metadata: " + name);
                }
                var old = physicalFile(file);
                if (old.size() > MAX_METADATA_BYTES) {
                    throw new IOException("Syncmatica metadata exceeds the capture limit: " + name);
                }
                byte[] value;
                try (var input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
                    value = input.readNBytes(MAX_METADATA_BYTES + 1);
                }
                requireStable(old, physicalFile(file), file);
                if (value.length != old.size()) {
                    throw new IOException("Syncmatica metadata changed while reading: " + name);
                }
                files.put(name, value);
            }
        }
        if (!files.containsKey("config.json")) {
            throw new IOException("Missing committed Syncmatica world configuration");
        }
        var index = files.get(INDEX);
        try {
            if (index == null && source.byId().isEmpty()) {
                var empty = new JsonObject();
                empty.add("placements", source.placements());
                files.put(INDEX, empty.toString().getBytes(StandardCharsets.UTF_8));
            } else if (index == null || !decodePlacements(JsonParser.parseString(new String(index, StandardCharsets.UTF_8))
                    .getAsJsonObject().getAsJsonArray("placements")).equals(source.byId())) {
                throw new IOException("The Syncmatica placement index has not committed the live generation");
            }
            JsonParser.parseString(new String(files.get("config.json"), StandardCharsets.UTF_8)).getAsJsonObject();
            return files;
        } catch (RuntimeException invalid) {
            throw new IOException("Malformed committed Syncmatica world metadata", invalid);
        }
    }

    private static Map<String, JsonObject> decodePlacements(JsonArray placements) throws IOException {
        if (placements == null || placements.size() > MAX_ENTRIES) {
            throw new IOException("Invalid Syncmatica placement collection");
        }
        var byId = new LinkedHashMap<String, JsonObject>();
        for (var element : placements) {
            var placement = element.getAsJsonObject();
            if (byId.put(canonicalUuid(placement.get("id").getAsString(), false), placement) != null) {
                throw new IOException("Duplicate Syncmatica placement ID");
            }
        }
        return byId;
    }

    private static String canonicalUuid(String value, boolean content) throws IOException {
        var uuid = UUID.fromString(value);
        if (!uuid.toString().equals(value) || content && (uuid.version() != 3 || uuid.variant() != 2)) {
            throw new IOException("Noncanonical Syncmatica UUID");
        }
        return value;
    }

    private static BasicFileAttributes physicalFile(Path path) throws IOException {
        var attributes = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!attributes.isRegularFile() || !path.toRealPath().equals(path)) {
            throw new IOException("Syncmatica capture requires a physical regular file: " + path.getFileName());
        }
        return attributes;
    }

    private static void physicalDirectory(Path path) throws IOException {
        if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS) || !path.toRealPath().equals(path)) {
            throw new IOException("Syncmatica capture requires a physical directory: " + path.getFileName());
        }
    }

    private static void requireStable(BasicFileAttributes old, BasicFileAttributes latest, Path path) throws IOException {
        if (old.size() != latest.size() || !Objects.equals(old.fileKey(), latest.fileKey())
                || !old.creationTime().equals(latest.creationTime()) || !old.lastModifiedTime().equals(latest.lastModifiedTime())) {
            throw new IOException("The Syncmatica file changed during preparation: " + path.getFileName());
        }
    }

    private static Blob copy(Path source, Path target, long expected, long deadline, BooleanSupplier eligible) throws IOException {
        if (expected < 1 || expected > MAX_BLUEPRINT_BYTES) {
            throw new IOException("Syncmatica blueprint exceeds the size limit: " + source.getFileName());
        }
        var strong = digest("SHA-256");
        var nativeHash = digest("MD5");
        byte[] buffer = new byte[128 * 1024];
        long size = 0;
        try (var stream = Files.newInputStream(source, LinkOption.NOFOLLOW_LINKS);
             var output = Files.newOutputStream(target, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            for (int length; (length = stream.read(buffer)) != -1;) {
                requireEligible(deadline, eligible);
                size += length;
                if (size > expected) {
                    throw new IOException("Syncmatica blueprint grew during capture: " + source.getFileName());
                }
                strong.update(buffer, 0, length);
                nativeHash.update(buffer, 0, length);
                output.write(buffer, 0, length);
            }
        }
        if (size != expected) {
            throw new IOException("Syncmatica blueprint was truncated: " + source.getFileName());
        }
        return new Blob(size, HexFormat.of().formatHex(strong.digest()), UUID.nameUUIDFromBytes(nativeHash.digest()));
    }

    private static void requireEligible(long deadline, BooleanSupplier eligible) throws IOException {
        if (!eligible.getAsBoolean() || System.nanoTime() - deadline >= 0) {
            throw new InterruptedIOException("Syncmatica snapshot preparation or archive expired");
        }
    }

    private static Object call(Object instance, String name) throws ReflectiveOperationException {
        return instance.getClass().getMethod(name).invoke(instance);
    }

    private static Map<?, ?> mapField(Object instance, String owner, String name) throws ReflectiveOperationException {
        var field = Class.forName(owner).getDeclaredField(name);
        if (!field.trySetAccessible()) {
            throw new IllegalAccessException(name);
        }
        return (Map<?, ?>) field.get(instance);
    }

    private static boolean verifyJar() {
        try {
            var mod = FabricLoader.getInstance().getModContainer("syncmatica").orElse(null);
            if (mod == null || !VERSION.equals(mod.getMetadata().getVersion().getFriendlyString())) {
                return false;
            }
            var paths = mod.getOrigin().getPaths();
            if (paths.size() != 1) {
                return false;
            }
            var path = paths.getFirst();
            var sha = digest("SHA-256");
            try (var stream = Files.newInputStream(path)) {
                byte[] buffer = new byte[128 * 1024];
                for (int length; (length = stream.read(buffer)) != -1;) {
                    sha.update(buffer, 0, length);
                }
            }
            return JAR_SHA256.equals(HexFormat.of().formatHex(sha.digest()));
        } catch (IOException | RuntimeException failure) {
            return false;
        }
    }

    private static MessageDigest digest(String name) {
        try {
            return MessageDigest.getInstance(name);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static void deletePrivateCache(Path path) throws IOException {
        if (!path.getFileName().toString().startsWith("point-") || !path.getParent().getFileName().toString().equals("roe-syncmatica-pins")) {
            throw new IOException("Refusing to delete an unowned Syncmatica pin directory");
        }
        physicalDirectory(path);
        try (var files = Files.newDirectoryStream(path)) {
            for (var item : files) {
                String name = item.getFileName().toString();
                if (!name.endsWith(".litematic")) {
                    throw new IOException("Unexpected entry in private Syncmatica pins");
                }
                try {
                    canonicalUuid(name.substring(0, name.length() - ".litematic".length()), true);
                } catch (IllegalArgumentException invalid) {
                    throw new IOException("Unexpected name in private Syncmatica pins", invalid);
                }
                physicalFile(item);
                Files.delete(item);
            }
        }
        Files.delete(path);
    }

    private record Header(long generation, Path metadata, Path library, String encodedIndex, long readLockNanos) {}
    private record Snapshot(MinecraftServer server, long generation, Path metadata, Path library,
                            JsonArray placements, Map<String, JsonObject> byId, Set<String> fileNames, long readLockNanos) {}
    private record Blob(long size, String sha256, UUID nativeId) {}

    public static final class Prepared implements AutoCloseable {
        private final Snapshot source;
        private final Map<String, byte[]> metadata;
        private final TreeMap<String, Blob> files;
        private final Path cache;
        private final AtomicBoolean cut = new AtomicBoolean();
        private final AtomicBoolean closed = new AtomicBoolean();

        private Prepared(Snapshot source, Map<String, byte[]> metadata, TreeMap<String, Blob> files, Path cache) {
            this.source = source;
            this.metadata = metadata;
            this.files = files;
            this.cache = cache;
        }

        public long preparationReadLockNanos() {
            return source.readLockNanos();
        }

        /** Writes only the detached prepared generation to this backup's private world. */
        public synchronized void write(Path world, long deadline, BooleanSupplier eligible) throws IOException {
            if (!cut.get() || closed.get()) {
                throw new IOException("Unselected or retired Syncmatica preparation");
            }
            requireEligible(deadline, eligible);
            Path config = world.resolve("syncmatica");
            Files.createDirectories(config);
            physicalDirectory(config);
            for (String name : METADATA) {
                Path target = config.resolve(name);
                byte[] value = metadata.get(name);
                if (value == null) {
                    Files.deleteIfExists(target);
                } else {
                    Files.write(target, value, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING,
                            StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
                }
            }
            Path stage = Files.createDirectory(world.resolve(ARCHIVE));
            Path blobs = Files.createDirectory(stage.resolve("blobs"));
            var manifest = new JsonObject();
            manifest.addProperty("version", 1);
            manifest.addProperty("placements_sha256", HexFormat.of().formatHex(digest("SHA-256").digest(metadata.get(INDEX))));
            var entries = new JsonArray();
            for (var entry : files.entrySet()) {
                requireEligible(deadline, eligible);
                var expected = entry.getValue();
                String name = entry.getKey();
                if (!expected.equals(copy(cache.resolve(name), blobs.resolve(name), expected.size(), deadline, eligible))) {
                    throw new IOException("Prepared Syncmatica blueprint failed archive integrity: " + name);
                }
                var row = new JsonObject();
                row.addProperty("name", name);
                row.addProperty("size", expected.size());
                row.addProperty("sha256", expected.sha256());
                entries.add(row);
            }
            manifest.add("files", entries);
            Files.writeString(stage.resolve("manifest.json"), manifest.toString(), StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW);
        }

        @Override
        public synchronized void close() throws IOException {
            if (closed.compareAndSet(false, true)) {
                deletePrivateCache(cache);
            }
        }
    }
}
