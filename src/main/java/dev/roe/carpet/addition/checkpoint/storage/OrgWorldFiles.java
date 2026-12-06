package dev.roe.carpet.addition.checkpoint.storage;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import carpet.patches.EntityPlayerMPFake;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.DateTimeException;
import java.time.LocalDateTime;
import java.time.format.ResolverStyle;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.storage.FileNameDateFormatter;
import net.minecraft.world.level.storage.LevelResource;

/** Observes the pinned ORG release and detaches its world files before the simulation cut. */
public final class OrgWorldFiles {
    public static final Path ROOT = Path.of("config", "carpet-org-addition");
    private static final Path CARPET_CONF = Path.of("carpet.conf");
    private static final String BACKUP_PREFIX = "backup_";
    private static final String CARPET_BACKUP_SUFFIX = "_carpet.conf";
    private static final Pattern CARPET_BACKUP =
            Pattern.compile("backup_(-?(?:0|[1-9][0-9]{0,18}))_carpet\\.conf");
    private static final Path LEGACY = Path.of("carpetorgaddition");
    private static final Path PLAYER_BACKUPS = Path.of("backups", "playerdata");
    private static final Pattern PLAYER_BACKUP_FILE = Pattern.compile("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}\\.dat");
    private static final java.time.format.DateTimeFormatter PLAYER_BACKUP_DATE =
            FileNameDateFormatter.FORMATTER.withResolverStyle(ResolverStyle.STRICT);
    private static final Set<String> DIRECTORIES = Set.of("", "player_data", "player_data/graveyard", "express",
            "waypoint", "spectator", "backups", "backups/playerdata", "debug", "debug/io");
    private static final Path RULESELF = ROOT.resolve("ruleself.json");
    private static final Set<String> ROOT_JSON = Set.of("rules.json", "permission.json", "data_version.json", "ruleself.json");
    private static final int MAX_FILES = 2048;
    private static final int MAX_FILE_BYTES = 1 << 20;
    private static final long MAX_BYTES = 16L << 20;
    private static final Mutation UNTRACKED = new Mutation(null, null, null);
    private static Session current;

    private OrgWorldFiles() {}

    private static final class Session {
        private final MinecraftServer server;
        private final Path world;
        private final Path root;
        private final Path legacy;
        private final Path externalConfig;
        private final Set<Path> deleted = new HashSet<>();
        private long generation;
        private int writes;
        private boolean ready;
        private boolean preparing;
        private BooleanSupplier dirtyPresets;
        private Supplier<JsonObject> perPlayerRules;
        private Method safeAfkThreshold;
        private CarpetMigration migration;
        private byte[] migratedCarpetConfig;
        private String failure;
        private String inventoryFailure;
        private Prepared prepared;

        private Session(MinecraftServer server) {
            this.server = server;
            world = absolute(server.getWorldPath(LevelResource.ROOT));
            root = world.resolve(ROOT);
            legacy = world.resolve(LEGACY);
            externalConfig = absolute(FabricLoader.getInstance().getConfigDir()).resolve("carpetorgaddition");
        }
    }

    private record Prepared(long generation, byte[] rules, JsonObject perPlayerRules, NativeModFiles.Overlay overlay) {}
    private record CarpetMigration(Path backup, byte[] original) {}

    /** Installation compatibility is verified at Mixin initialization. This method does not read files. */
    public static synchronized void attach(MinecraftServer server) {
        if (OrgRulesCompatibility.verified() && server.isDedicatedServer()
                && (current == null || current.server != server)) {
            current = new Session(server);
            if (!server.isSameThread()) {
                fail(current, "ORG initialized outside the game thread");
            }
        }
    }

    public static synchronized void detach(MinecraftServer server) {
        if (current != null && current.server == server) {
            current = null;
        }
    }

    public static synchronized void bindPresets(MinecraftServer server, BooleanSupplier dirty) {
        if (current != null && current.server == server) {
            current.dirtyPresets = dirty;
        }
    }

    public static synchronized void bindPerPlayerRules(MinecraftServer server, Supplier<JsonObject> rules) {
        if (current != null && current.server == server) {
            current.perPlayerRules = rules;
        }
    }

    public static synchronized void ready(MinecraftServer server) {
        if (current != null && current.server == server && server.isSameThread()) {
            try {
                var constants = Class.forName("boat.carpetorgaddition.CarpetOrgAdditionConstants");
                var org = Class.forName("boat.carpetorgaddition.CarpetOrgAddition");
                var io = Class.forName("boat.carpetorgaddition.util.IOUtils");
                Path configuration = absolute((Path) io.getField("CONFIGURE_DIRECTORY").get(null));
                if (!configuration.equals(current.externalConfig)) {
                    fail(current, "ORG uses a custom process configuration path");
                }
                if ((boolean) constants.getMethod("isEnableHiddenFunction").invoke(null)
                        || (boolean) org.getMethod("isDebugMode").invoke(null)) {
                    fail(current, "ORG hidden or debug functionality is enabled outside the reviewed persistence scope");
                }
                var afk = Class.forName("boat.carpetorgaddition.periodic.fakeplayer.FakePlayerSafeAfkInterface");
                current.safeAfkThreshold = afk.getMethod("carpet_Org_Addition$getHealthThreshold");
            } catch (ReflectiveOperationException | LinkageError error) {
                fail(current, "ORG runtime module state could not be verified");
            }
            current.ready = true;
            refresh(current);
        }
    }

    private static boolean installed() {
        return FabricLoader.getInstance().isModLoaded("carpet-org-addition");
    }

    /** Only these world-relative file lanes are claimed by the adapter. */
    public static synchronized boolean owns(Path relative) {
        if (current != null && current.migration != null && current.migration.backup().equals(relative)) {
            return true;
        }
        return !relative.isAbsolute() && relative.equals(relative.normalize())
                && relative.startsWith(ROOT) && !relative.equals(ROOT) && isSupportedFile(ROOT.relativize(relative));
    }

    static boolean isCarpetBackupCandidate(Path relative) {
        if (relative.isAbsolute() || relative.getNameCount() != 1) {
            return false;
        }
        String name = relative.toString().toLowerCase(java.util.Locale.ROOT);
        return name.startsWith(BACKUP_PREFIX) && name.contains(CARPET_BACKUP_SUFFIX);
    }

    /** Previous backups are inert files from the sealed baseline, separate from a witnessed migration. */
    static synchronized boolean ownsHistoricalCarpetBackup(MinecraftServer server, Path relative) throws IOException {
        if (!isCarpetBackupCandidate(relative)) {
            return false;
        }
        if (!isNativeCarpetBackup(relative)) {
            throw new IOException("Invalid ORG Carpet backup name: " + relative);
        }
        if (current == null || current.server != server || !OrgRulesCompatibility.verified()) {
            throw new IOException("The ORG Carpet backup has no verified native owner: " + relative);
        }
        return current.migration == null || !current.migration.backup().equals(relative);
    }

    private static boolean isNativeCarpetBackup(Path relative) {
        if (relative.isAbsolute() || relative.getNameCount() != 1) {
            return false;
        }
        var parts = CARPET_BACKUP.matcher(relative.toString());
        if (!parts.matches()) {
            return false;
        }
        String time = parts.group(1);
        try {
            return Long.toString(Long.parseLong(time)).equals(time);
        } catch (NumberFormatException invalidTimestamp) {
            return false;
        }
    }

    /** Called on the game thread at preflight. May request background preparation. */
    public static synchronized void requireSupported(MinecraftServer server, long deadline) throws IOException {
        if (installed()) {
            checked(server, deadline);
        }
    }

    public static synchronized NativeModFiles.Overlay capture(MinecraftServer server, long deadline) throws IOException {
        if (!installed()) {
            return new NativeModFiles.Overlay(Map.of(), Set.of());
        }
        var session = checked(server, deadline);
        byte[] rules = OrgWorldRules.capture(server);
        if (!java.util.Arrays.equals(session.prepared.rules(), rules)) {
            throw new IOException("ORG native rules differ from the prepared filesystem version");
        }
        requireDeadline(deadline);
        return session.prepared.overlay();
    }

    /** Worker-safe publication fence. Healthy later writes do not invalidate the selected immutable bytes. */
    public static synchronized void requireHealthy(MinecraftServer server) throws IOException {
        if (!installed()) {
            return;
        }
        if (current == null || current.server != server || !current.ready) {
            throw new IOException("ORG native world-file observers are unavailable");
        }
        if (current.failure != null) {
            throw new IOException(current.failure);
        }
        if (current.migration != null && current.migratedCarpetConfig == null) {
            throw new IOException("ORG Carpet config migration did not finish its native rewrite");
        }
        if (current.writes != 0) {
            throw new IOException("ORG native operation has not reached durable completion");
        }
    }

    private static Session checked(MinecraftServer server, long deadline) throws IOException {
        requireDeadline(deadline);
        if (!OrgRulesCompatibility.verified()) {
            throw new IOException("ORG release or enabled hidden modules are outside the reviewed persistence scope");
        }
        requireHealthy(server);
        Session session = current;
        if (!server.isSameThread() || session.dirtyPresets == null || session.perPlayerRules == null) {
            throw new IOException("ORG world-file cut requires the game thread and its preset owner");
        }
        if (session.dirtyPresets.getAsBoolean()) {
            throw new IOException("ORG has an unflushed fake-player preset");
        }
        if (session.inventoryFailure != null) {
            String detail = session.inventoryFailure;
            refresh(session);
            throw new IOException(detail);
        }
        if (session.prepared == null || session.generation != session.prepared.generation()) {
            refresh(session);
            throw new IOException("ORG world files are being prepared in the background");
        }
        JsonObject liveRules;
        try {
            liveRules = session.perPlayerRules.get();
        } catch (RuntimeException unsupported) {
            throw new IOException("ORG per-player rules exceed the capture budget", unsupported);
        }
        if (!liveRules.equals(session.prepared.perPlayerRules())) {
            throw new IOException("ORG has unflushed per-player rules");
        }
        requireInactiveSafeAfk(session);
        return session;
    }

    private static void requireInactiveSafeAfk(Session session) throws IOException {
        if (session.server.getPlayerList().getPlayers().size() > 64) {
            throw new IOException("ORG safe AFK state exceeds the player inspection budget");
        }
        for (var player : session.server.getPlayerList().getPlayers()) {
            if (player instanceof EntityPlayerMPFake) {
                try {
                    if ((float) session.safeAfkThreshold.invoke(player) > 0) {
                        throw new IOException("ORG has an active safe AFK threshold outside verified actor recovery");
                    }
                } catch (ReflectiveOperationException error) {
                    throw new IOException("ORG safe AFK owner differs from the installed runtime", error);
                }
            }
        }
    }

    public static synchronized Mutation begin(Path path, String operation) {
        return begin(path, operation, false);
    }

    public static synchronized Mutation beginDeletion(Path path) {
        return begin(path, "delete", true);
    }

    private static Mutation begin(Path path, String operation, boolean deletion) {
        Session session = current;
        Path absolute = absolute(path);
        if (session == null) {
            return UNTRACKED;
        }
        if (!absolute.startsWith(session.root)) {
            if (absolute.startsWith(session.legacy)) {
                fail(session, "ORG legacy world data requires a new sealed baseline after migration");
            } else if (session.ready && absolute.startsWith(session.externalConfig) && isRuntimeGlobalFile(absolute)) {
                fail(session, "ORG changed live process-wide settings outside the world archive");
            }
            return UNTRACKED;
        }
        if (!session.server.isSameThread()) {
            fail(session, "ORG modified a world file outside the game thread");
        }
        Path relative = session.world.relativize(absolute);
        Path local = session.root.relativize(absolute);
        boolean backupDirectory = deletion && isPlayerBackupDirectory(local)
                && (Files.isDirectory(absolute, LinkOption.NOFOLLOW_LINKS)
                || Files.notExists(absolute, LinkOption.NOFOLLOW_LINKS));
        if (relative.getNameCount() > 2 && !backupDirectory && !isSupportedFile(local)) {
            fail(session, "ORG has an unreviewed world writer: " + relative);
        }
        session.generation++;
        session.writes++;
        return new Mutation(session, relative, operation, backupDirectory);
    }

    public static synchronized Mutation beginParcel(MinecraftServer server, String operation) {
        return current != null && current.server == server
                ? begin(current.root, operation) : UNTRACKED;
    }

    public static synchronized Mutation beginWorldPath(MinecraftServer server, Path relative, String operation) {
        return current != null && current.server == server
                ? begin(current.world.resolve(relative), operation) : UNTRACKED;
    }

    public static synchronized void nativePlayerBackupCopyFailed(Path target) {
        Path path = absolute(target);
        if (current != null && path.startsWith(current.root) && isPlayerBackupFile(current.root.relativize(path))) {
            fail(current, "ORG native player history copy did not complete");
        }
    }

    public static synchronized void nativeReadFailed(Path path) {
        if (current != null && absolute(path).startsWith(current.root)) {
            fail(current, "ORG could not read " + current.root.relativize(absolute(path)));
        }
    }

    public static synchronized void nativeLoadFailed(String table) {
        if (current != null) {
            fail(current, "ORG could not load " + table + " from disk");
        }
    }

    public static synchronized void legacyMigration(MinecraftServer server) {
        if (current != null && current.server == server) {
            fail(current, "ORG migrated legacy world data after the sealed baseline was opened");
        }
    }

    public static synchronized void offlineSearchStarted(MinecraftServer server) {
        if (current != null && current.server == server) {
            fail(current, "ORG started an offline-player search that can migrate player data outside the reviewed owner");
        }
    }

    public static synchronized byte[] carpetMigrationBefore(MinecraftServer server) {
        return current == null || current.server != server || current.migration == null
                || current.migratedCarpetConfig == null ? null : current.migration.original().clone();
    }

    public static synchronized byte[] carpetMigrationAfter(MinecraftServer server) {
        return current == null || current.server != server || current.migratedCarpetConfig == null
                ? null : current.migratedCarpetConfig.clone();
    }

    /** Called only around the actual copy inside ORG's startup migration backup method. */
    public static synchronized MigrationCopy beginCarpetMigrationBackup(Path source, Path destination) {
        Session session = current;
        if (session == null || !session.world.resolve(CARPET_CONF).equals(absolute(source))) {
            return null;
        }
        Path target = absolute(destination);
        if (session.ready || !session.server.isSameThread() || session.migration != null
                || !session.world.equals(target.getParent())
                || !isNativeCarpetBackup(target.getFileName())) {
            fail(session, "ORG native Carpet config migration destination or timing differs");
            return null;
        }
        if (!Files.notExists(target, LinkOption.NOFOLLOW_LINKS)) {
            fail(session, "ORG native Carpet config migration destination was already occupied or inaccessible");
            return null;
        }
        session.generation++;
        session.writes++;
        return new MigrationCopy(session, target);
    }

    public static synchronized void carpetMigrationBackupFailed(Path source) {
        if (current != null && current.world.resolve(CARPET_CONF).equals(absolute(source))) {
            fail(current, "ORG native Carpet migration backup did not complete");
        }
    }

    public static synchronized Mutation beginCarpetMigrationRewrite(Path file, String text, java.nio.charset.Charset charset) {
        Session session = current;
        if (session == null || !session.world.resolve(CARPET_CONF).equals(absolute(file))) {
            return UNTRACKED;
        }
        if (session.ready || !session.server.isSameThread() || session.migration == null
                || session.migratedCarpetConfig != null || !StandardCharsets.UTF_8.equals(charset)
                || text.length() > MAX_FILE_BYTES) {
            fail(session, "ORG native Carpet config rewrite has no startup migration witness");
            return UNTRACKED;
        }
        byte[] data = text.getBytes(charset);
        if (data.length > MAX_FILE_BYTES) {
            fail(session, "ORG native Carpet config rewrite exceeds its byte limit");
            return UNTRACKED;
        }
        session.generation++;
        session.writes++;
        Mutation operation = new Mutation(session, CARPET_CONF, "rewrite migrated Carpet config");
        operation.carpetRewrite = data;
        return operation;
    }

    private static boolean isRuntimeGlobalFile(Path path) {
        String file = path.getFileName().toString();
        return file.equals("carpet-org-addition.json") || file.equals("custom_command_name.json");
    }

    private static void fail(Session session, String reason) {
        if (session.failure == null) {
            session.failure = reason;
        }
    }

    private static void refresh(Session session) {
        if (!session.ready || session.preparing || session.writes != 0 || session.failure != null) {
            return;
        }
        session.preparing = true;
        session.inventoryFailure = null;
        long generation = session.generation;
        Thread.ofVirtual().name("roe-org-world-file-inventory").start(() -> prepare(session, generation));
    }

    private static void prepare(Session session, long generation) {
        Prepared result = null;
        String failure = null;
        try {
            var files = inventory(session);
            byte[] ruleself = files.get(RULESELF);
            JsonObject personalRules = ruleself == null ? new JsonObject()
                    : JsonParser.parseString(new String(ruleself, StandardCharsets.UTF_8))
                            .getAsJsonObject().getAsJsonObject("ruleself");
            Set<Path> removed;
            synchronized (OrgWorldFiles.class) {
                removed = new HashSet<>(session.deleted);
            }
            removed.removeAll(files.keySet());
            byte[] rules = files.get(OrgWorldRules.FILE);
            if (rules == null) {
                removed.add(OrgWorldRules.FILE);
            }
            result = new Prepared(generation, rules, personalRules, new NativeModFiles.Overlay(files, removed));
        } catch (IOException | RuntimeException error) {
            failure = "ORG could not validate its world-file inventory: " + error.getMessage();
        }
        synchronized (OrgWorldFiles.class) {
            session.preparing = false;
            if (session != current || session.failure != null) {
                return;
            }
            if (session.generation != generation || session.writes != 0) {
                refresh(session);
                return;
            }
            session.inventoryFailure = failure;
            if (failure == null) {
                session.prepared = result;
            }
        }
    }

    private static Map<Path, byte[]> inventory(Session session) throws IOException {
        if (!Files.notExists(session.legacy, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("legacy directory still exists");
        }
        if (session.externalConfig.startsWith(session.world)
                || !Files.notExists(session.externalConfig, LinkOption.NOFOLLOW_LINKS)
                && !session.externalConfig.toRealPath().equals(session.externalConfig)) {
            throw new IOException("external ORG configuration root is redirected");
        }
        var external = externalFiles(session.externalConfig);
        var files = new HashMap<Path, byte[]>();
        CarpetMigration migration;
        synchronized (OrgWorldFiles.class) {
            migration = session.migration;
        }
        if (migration != null) {
            Path source = session.world.resolve(migration.backup());
            requireNoExternalAlias(source, Files.readAttributes(source, BasicFileAttributes.class,
                    LinkOption.NOFOLLOW_LINKS), external);
            byte[] actual = boundedPlainFile(source);
            if (!java.util.Arrays.equals(actual, migration.original())) {
                throw new IOException("native Carpet migration backup changed after the write");
            }
            files.put(migration.backup(), actual);
        }
        if (Files.notExists(session.root, LinkOption.NOFOLLOW_LINKS)) {
            return Map.copyOf(files);
        }
        if (!session.root.toRealPath().equals(session.root)) {
            throw new IOException("world configuration directory has a redirected path");
        }
        Files.walkFileTree(session.root, Set.of(), 5, new SimpleFileVisitor<Path>() {
            private int entries = files.size();
            private long bytes = migration == null ? 0 : migration.original().length;

            @Override
            public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attributes) throws IOException {
                reserve();
                Path relative = session.root.relativize(directory);
                if (!directory.toRealPath().equals(directory)
                        || !DIRECTORIES.contains(portable(relative)) && !isPlayerBackupDirectory(relative)) {
                    throw new IOException("unreviewed directory " + relative);
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                reserve();
                Path relative = session.root.relativize(file);
                if (!attributes.isRegularFile() || !isSupportedFile(relative) || attributes.size() > MAX_FILE_BYTES) {
                    throw new IOException("unreviewed file or oversized content " + relative);
                }
                requireNoExternalAlias(file, attributes, external);
                try (var input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
                    byte[] data = input.readNBytes(MAX_FILE_BYTES + 1);
                    bytes += data.length;
                    if (data.length > MAX_FILE_BYTES || bytes > MAX_BYTES || data.length != attributes.size()) {
                        throw new IOException("unstable or oversized file content " + relative);
                    }
                    validate(relative, data);
                    files.put(ROOT.resolve(relative), data);
                }
                return FileVisitResult.CONTINUE;
            }

            private void reserve() throws IOException {
                if (++entries > MAX_FILES) {
                    throw new IOException("file entry limit exceeded");
                }
            }
        });
        return Map.copyOf(files);
    }

    private record ExternalFile(Path path, Object key) {}

    private static List<ExternalFile> externalFiles(Path root) throws IOException {
        var observed = new java.util.ArrayList<ExternalFile>();
        for (String name : List.of("carpet-org-addition.json", "custom_command_name.json", "profile.json")) {
            Path file = root.resolve(name);
            if (!Files.notExists(file, LinkOption.NOFOLLOW_LINKS)) {
                var attributes = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (!attributes.isRegularFile() || !file.toRealPath().equals(file)) {
                    throw new IOException("external ORG configuration file is redirected");
                }
                observed.add(new ExternalFile(file, attributes.fileKey()));
            }
        }
        return observed;
    }

    private static void requireNoExternalAlias(Path file, BasicFileAttributes attributes,
                                               List<ExternalFile> external) throws IOException {
        Object key = attributes.fileKey();
        for (ExternalFile other : external) {
            boolean same = key != null && other.key() != null ? key.equals(other.key())
                    : Files.isSameFile(file, other.path());
            if (same) {
                throw new IOException("external ORG configuration aliases a world file");
            }
        }
    }

    private static byte[] boundedPlainFile(Path file) throws IOException {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || !file.toRealPath().equals(file)) {
            throw new IOException("ORG migration backup is not a plain file");
        }
        try (var input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            byte[] bytes = input.readNBytes(MAX_FILE_BYTES + 1);
            if (bytes.length > MAX_FILE_BYTES) {
                throw new IOException("ORG migration backup exceeds its byte limit");
            }
            return bytes;
        }
    }

    private static boolean isSupportedFile(Path relative) {
        int depth = relative.getNameCount();
        String name = relative.getFileName().toString();
        String parent = depth >= 2 ? relative.getName(0).toString() : "";
        return depth == 1 && (ROOT_JSON.contains(name) || "safeafk.properties".equals(name))
                || depth == 2 && "express".equals(parent) && name.endsWith(".nbt")
                || depth == 2 && Set.of("player_data", "waypoint", "spectator").contains(parent)
                        && name.endsWith(".json")
                || depth == 3 && "player_data".equals(parent) && "graveyard".equals(relative.getName(1).toString())
                        && name.startsWith("resident_") && name.endsWith(".json")
                || depth == 4 && OrgRulesCompatibility.verified() && isPlayerBackupFile(relative);
    }

    private static boolean isPlayerBackupFile(Path relative) {
        return relative.getNameCount() == 4 && relative.startsWith(PLAYER_BACKUPS)
                && PLAYER_BACKUP_FILE.matcher(relative.getFileName().toString()).matches()
                && isPlayerBackupDirectory(relative.getParent());
    }

    private static boolean isPlayerBackupDirectory(Path relative) {
        if (relative.getNameCount() != 3 || !relative.startsWith(PLAYER_BACKUPS)) {
            return false;
        }
        String name = relative.getFileName().toString();
        int separator = name.lastIndexOf('_');
        if (separator < 0) {
            return false;
        }
        String date = name.substring(0, separator);
        String version = name.substring(separator + 1);
        try {
            int dataVersion = Integer.parseInt(version);
            var time = LocalDateTime.parse(date, PLAYER_BACKUP_DATE);
            return dataVersion > 0 && Integer.toString(dataVersion).equals(version)
                    && PLAYER_BACKUP_DATE.format(time).equals(date);
        } catch (DateTimeException | NumberFormatException invalid) {
            return false;
        }
    }

    private static void validate(Path relative, byte[] data) throws IOException {
        // ORG copies these originals before migrating player data. Preserve even historical or damaged NBT verbatim.
        if (isPlayerBackupFile(relative)) {
            return;
        }
        String name = relative.getFileName().toString();
        try {
            if (name.endsWith(".nbt")) {
                try (var stream = new java.io.DataInputStream(new ByteArrayInputStream(data))) {
                    var tag = NbtIo.read(stream, NbtAccounter.create(MAX_FILE_BYTES * 4L));
                    if (tag.getString("sender").isEmpty() || tag.getString("recipient").isEmpty()
                            || !tag.contains("items") || !tag.contains("time") || stream.read() != -1) {
                        throw new IOException("invalid parcel NBT");
                    }
                }
            } else if (name.endsWith(".properties")) {
                var properties = new Properties();
                try (var input = new InputStreamReader(new ByteArrayInputStream(data), StandardCharsets.UTF_8.newDecoder())) {
                    properties.load(input);
                }
                for (String key : properties.stringPropertyNames()) {
                    float limit = Float.parseFloat(properties.getProperty(key));
                    if (!Float.isFinite(limit) || limit > 0) {
                        throw new IOException("active or non-finite saved safe AFK threshold outside verified actor recovery");
                    }
                }
            } else {
                try (var input = new InputStreamReader(new ByteArrayInputStream(data), StandardCharsets.UTF_8.newDecoder())) {
                    JsonObject json = JsonParser.parseReader(input).getAsJsonObject();
                    validateJson(relative, json);
                }
            }
        } catch (RuntimeException | IOException error) {
            throw new IOException("invalid native file " + relative, error);
        }
    }

    private static void validateJson(Path relative, JsonObject json) throws IOException {
        String name = relative.getFileName().toString();
        if ("permission.json".equals(name) && !json.get("permission").isJsonObject()) {
            throw new IOException("missing ORG permissions");
        }
        if ("rules.json".equals(name) && !json.get("rules").isJsonObject()) {
            throw new IOException("missing ORG rules");
        }
        if ("ruleself.json".equals(name) && !json.get("ruleself").isJsonObject()) {
            throw new IOException("missing ORG per-player rules");
        }
        if (relative.getNameCount() >= 2) {
            String root = relative.getName(0).toString();
            boolean preset = "player_data".equals(root) && relative.getNameCount() == 2;
            if ("player_data".equals(root) && relative.getNameCount() == 3) {
                if (!json.get("players").isJsonObject()) {
                    throw new IOException("invalid ORG resident history");
                }
            }
            if ("waypoint".equals(root) || "spectator".equals(root) || preset) {
                JsonObject position = json.getAsJsonObject("pos");
                if (!Double.isFinite(position.get("x").getAsDouble())
                        || !Double.isFinite(position.get("y").getAsDouble())
                        || !Double.isFinite(position.get("z").getAsDouble())
                        || !json.get("dimension").getAsJsonPrimitive().isString()) {
                    throw new IOException("invalid ORG position");
                }
                if ("spectator".equals(root)) {
                    JsonObject direction = json.getAsJsonObject("direction");
                    if (!Double.isFinite(direction.get("yaw").getAsDouble())
                            || !Double.isFinite(direction.get("pitch").getAsDouble())) {
                        throw new IOException("invalid ORG direction");
                    }
                }
            }
        }
    }

    private static String portable(Path path) {
        return path.toString().replace('\\', '/');
    }

    private static Path absolute(Path path) {
        return path.toAbsolutePath().normalize();
    }

    private static void requireDeadline(long deadline) throws IOException {
        if (System.nanoTime() - deadline >= 0) {
            throw new IOException("ORG world-file cut budget expired");
        }
    }

    public interface Preset {
        boolean roe$isDirty();
    }

    public static final class MigrationCopy implements AutoCloseable {
        private final Session session;
        private final Path destination;
        private byte[] copied;
        private boolean closed;

        private MigrationCopy(Session session, Path destination) {
            this.session = session;
            this.destination = destination;
        }

        public void succeeded() {
            try {
                // This is the startup-only Carpet migration, before the baseline opens. The archive
                // selection itself never re-reads the gameplay thread's inputs.
                copied = boundedPlainFile(destination);
            } catch (IOException unverified) {
                // Preserve the native return. The owner refuses because the copy has no byte proof.
            }
        }

        @Override
        public void close() {
            synchronized (OrgWorldFiles.class) {
                if (closed || current != session) {
                    return;
                }
                closed = true;
                if (copied == null) {
                    fail(session, "ORG native Carpet migration backup did not complete");
                } else {
                    session.migration = new CarpetMigration(session.world.relativize(destination), copied);
                }
                session.writes--;
                session.generation++;
                refresh(session);
            }
        }
    }

    public static final class Mutation implements AutoCloseable {
        private final Session session;
        private final Path path;
        private final String operation;
        private final boolean backupDirectory;
        private boolean success;
        private boolean removed;
        private boolean closed;
        private byte[] carpetRewrite;

        private Mutation(Session session, Path path, String operation) {
            this(session, path, operation, false);
        }

        private Mutation(Session session, Path path, String operation, boolean backupDirectory) {
            this.session = session;
            this.path = path;
            this.operation = operation;
            this.backupDirectory = backupDirectory;
        }

        public void succeeded() {
            if (session != null) {
                success = true;
            }
        }

        public void deleted() {
            if (session != null) {
                success = true;
                // Archive tombstones address files. Directory expiry removes each owned file first.
                removed = !backupDirectory;
            }
        }

        @Override
        public void close() {
            if (session == null) {
                return;
            }
            synchronized (OrgWorldFiles.class) {
                if (closed || current != session) {
                    return;
                }
                closed = true;
                if (!success) {
                    fail(session, "ORG native durable operation failed: " + operation + " " + path);
                } else if (carpetRewrite != null) {
                    session.migratedCarpetConfig = carpetRewrite;
                    try {
                        CarpetWorldFiles.observeCarpetMigration(session.world.resolve(CARPET_CONF),
                                session.migration.original().clone(), carpetRewrite.clone());
                    } catch (IOException | RuntimeException unsupported) {
                        fail(session, "ORG native migration could not transfer the rewritten Carpet config: "
                                + unsupported.getMessage());
                    }
                } else if (removed) {
                    if (session.deleted.size() == MAX_FILES && !session.deleted.contains(path)) {
                        fail(session, "ORG native deletion history exceeded its bound");
                    } else {
                        session.deleted.add(path);
                    }
                }
                session.writes--;
                session.generation++;
                refresh(session);
            }
        }
    }
}
