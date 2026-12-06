package dev.roe.carpet.addition.checkpoint.storage;

import carpet.CarpetServer;
import carpet.CarpetSettings;
import carpet.api.settings.CarpetRule;
import carpet.api.settings.SettingsManager;
import carpet.script.CarpetEventServer;
import carpet.script.ScriptHost;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.storage.LevelResource;

/** The pinned dedicated-server Carpet settings and Scarpet world file owners. */
public final class CarpetWorldFiles {
    private static final String CARPET_VERSION = "26.3+v260915";
    private static final String CARPET_SHA256 = "7c40b93e807ed914064176898037117097446c6cc76e6a80a856c8bf7f7659f9";
    private static final Path SCRIPTS = Path.of("scripts");
    private static final Path CARPET_CONF = Path.of("carpet.conf");
    private static final Path CRYSTAL_CARPET_CONF = Path.of("cca.conf");
    private static final String CRYSTAL_CARPET_EXTENSION =
            "com.github.crystal0404.mods.crystalcarpetaddition.CCAExtension";
    private static final Set<String> CRYSTAL_CARPET_TRANSIENT_RULES = Set.of(
            "EnderDragonPartCanUseEndPortal", "ItemShadowing", "RemoveHighSpeedPearls");
    private static final int MAX_FILES = 512;
    private static final int MAX_FILE_BYTES = 2 * 1024 * 1024;
    private static final long MAX_SCRIPT_BYTES = 12L * 1024 * 1024;
    private static volatile Session active;

    private CarpetWorldFiles() {}

    public interface SettingsOwner {
        ConfigVersion roe$configVersion(MinecraftServer server, Path relative) throws IOException;
        void roe$acceptConfigMigration(Path source, byte[] prior, byte[] result) throws IOException;
    }

    public interface ScriptHostAccess {
        Map<?, ScriptHost.ModuleData> roe$moduleData();
    }

    /** Null bytes specify established absence. Existing empty files have a zero-length array. */
    public static final class ConfigVersion {
        private final byte[] bytes;
        private final Map<String, String> rules;
        private final boolean locked;

        public ConfigVersion(byte[] bytes) {
            this.bytes = bytes == null ? null : bytes.clone();
            var selected = new HashMap<String, String>();
            boolean lock = false;
            if (bytes != null) {
                var lines = new String(bytes, StandardCharsets.UTF_8).lines().iterator();
                while (lines.hasNext()) {
                    String line = lines.next();
                    if (line.equalsIgnoreCase("locked")) {
                        lock = true;
                    }
                    String[] fields = line.split("\\s+", 2);
                    if (fields.length == 2 && !fields[0].startsWith("#") && !fields[1].startsWith("#")) {
                        selected.put(fields[0], fields[1]);
                    }
                }
            }
            rules = Map.copyOf(selected);
            locked = lock;
        }

        public byte[] bytes() {
            return bytes == null ? null : bytes.clone();
        }

        private boolean booleanRule(CarpetRule<?> rule, boolean fallback) throws IOException {
            String configured = rules.get(rule.name());
            if (configured != null) {
                return switch (configured) {
                    case "true" -> true;
                    case "false" -> false;
                    default -> throw new IOException("Carpet config contains an unsupported boolean value for " + rule.name());
                };
            }
            // The native loader disables command rules before it applies explicitly configured values.
            if (locked && rule.categories().contains("command")) {
                if (!rule.suggestions().contains("false")) {
                    throw new IOException("The Carpet lock behavior cannot be established for " + rule.name());
                }
                return false;
            }
            return fallback;
        }
    }

    private static final class Attestation {
        private static final boolean MATCHES = auditCarpet();
    }

    public static boolean supportedJar() {
        return Attestation.MATCHES;
    }

    private static boolean auditCarpet() {
        try {
            var mod = FabricLoader.getInstance().getModContainer("carpet").orElse(null);
            if (mod == null || !CARPET_VERSION.equals(mod.getMetadata().getVersion().getFriendlyString())) {
                return false;
            }
            var paths = mod.getOrigin().getPaths();
            if (paths.size() != 1 || !Files.isRegularFile(paths.getFirst(), LinkOption.NOFOLLOW_LINKS)) {
                return false;
            }
            var digest = MessageDigest.getInstance("SHA-256");
            try (var source = Files.newInputStream(paths.getFirst(), LinkOption.NOFOLLOW_LINKS)) {
                byte[] buffer = new byte[65536];
                for (int read; (read = source.read(buffer)) >= 0;) {
                    digest.update(buffer, 0, read);
                }
            }
            return CARPET_SHA256.equals(HexFormat.of().formatHex(digest.digest()));
        } catch (IOException | NoSuchAlgorithmException | RuntimeException ignored) {
            return false;
        }
    }

    /** Invoke before Carpet loads the dedicated world's rules and script modules. */
    static void attach(MinecraftServer server, boolean crystalCarpet) {
        if (!server.isDedicatedServer()) {
            return;
        }
        var session = new Session(server, crystalCarpet);
        active = session;
        if (!supportedJar()) {
            session.fail("the installed Carpet artifact is unsupported");
            return;
        }
        if (crystalCarpet) {
            try {
                requireCrystalCarpetRules(crystalCarpetManager(), null);
            } catch (IOException error) {
                session.fail(error.getMessage());
                return;
            } catch (RuntimeException error) {
                session.fail("the Crystal Carpet Addition runtime could not be inspected");
                return;
            }
        }
        try {
            session.readStartup();
        } catch (IOException | RuntimeException error) {
            session.fail("could not establish the startup Scarpet file inventory");
        }
    }

    public static void detach(MinecraftServer server) {
        Session session = active;
        if (session != null && session.server == server) {
            active = null;
        }
    }

    /** Hands a verified startup rewrite to the original owner of the shared Carpet world file. */
    public static void observeCarpetMigration(Path source, byte[] before, byte[] after) throws IOException {
        if (!FixedC2meBaseline.enabled() || !supportedJar()) {
            return;
        }
        if (!(CarpetServer.settingsManager instanceof SettingsOwner owner)) {
            throw new IOException("Carpet config has no native owner for its migration");
        }
        owner.roe$acceptConfigMigration(source, before, after);
    }

    public static boolean owns(Path worldRelative) {
        var session = active;
        if (session == null || !session.server.isSameThread()) {
            return false;
        }
        if (session.scripts.containsKey(worldRelative) || session.deleted.contains(worldRelative)
                || session.settingsPaths.contains(worldRelative)
                || worldRelative.equals(FixedFzsdScore.TEAM_CACHE) && isPinnedFzsdSource(session)) {
            return true;
        }
        if (worldRelative.getNameCount() != 1 || !worldRelative.toString().endsWith(".conf")) {
            return false;
        }
        var managed = new HashSet<Path>();
        CarpetServer.forEachManager(manager -> {
            if (manager instanceof SettingsOwner && manager.identifier().matches("[a-zA-Z0-9_-]+")) {
                managed.add(Path.of(manager.identifier() + ".conf"));
            }
        });
        session.settingsPaths = Set.copyOf(managed);
        return managed.contains(worldRelative);
    }

    static void requireSupported(MinecraftServer server, boolean crystalCarpet, long deadline) throws IOException {
        var session = session(server);
        requireDeadline(deadline);
        requireHealthy(server);
        var settings = selectSettings(session, crystalCarpet, deadline);
        requireSupportedScarpet(session, settings);
        requireDeadline(deadline);
    }

    static NativeModFiles.Overlay capture(MinecraftServer server, boolean crystalCarpet, long deadline)
            throws IOException {
        var session = session(server);
        requireHealthy(server);
        var settings = selectSettings(session, crystalCarpet, deadline);
        boolean fzsdScore = requireSupportedScarpet(session, settings);
        var files = new HashMap<>(session.scripts);
        var absent = new HashSet<>(session.deleted);
        if (fzsdScore) {
            files.put(FixedFzsdScore.TEAM_CACHE, FixedFzsdScore.teamCacheJson(server, deadline));
            absent.remove(FixedFzsdScore.TEAM_CACHE);
        }
        for (var entry : settings.entrySet()) {
            requireDeadline(deadline);
            byte[] bytes = entry.getValue().bytes();
            if (bytes == null) {
                absent.add(entry.getKey());
            } else {
                files.put(entry.getKey(), bytes);
            }
        }
        requireHealthy(server);
        requireDeadline(deadline);
        return new NativeModFiles.Overlay(files, absent);
    }

    /** Selects the rule loaded on cold start from its native world file proof, without live I/O. */
    public static boolean persistedBoolean(MinecraftServer server, String ruleName, boolean defaultValue)
            throws IOException {
        session(server);
        requireHealthy(server);
        var rules = new ArrayList<CarpetRule<?>>(1);
        CarpetServer.forEachManager(manager -> {
            CarpetRule<?> rule = manager.getCarpetRule(ruleName);
            if (rule != null) {
                rules.add(rule);
            }
        });
        if (rules.size() != 1 || rules.getFirst().type() != Boolean.class
                || !Boolean.valueOf(defaultValue).equals(rules.getFirst().defaultValue())) {
            throw new IOException("Carpet boolean rule has no unique, reviewed config owner: " + ruleName);
        }
        var rule = rules.getFirst();
        var manager = rule.settingsManager();
        if (!(manager instanceof SettingsOwner owner) || !manager.identifier().matches("[a-zA-Z0-9_-]+")) {
            throw new IOException("Carpet boolean rule's native world config is unavailable: " + ruleName);
        }
        var selected = owner.roe$configVersion(server, Path.of(manager.identifier() + ".conf"));
        return selected.booleanRule(rule, defaultValue);
    }

    /** Reads no live state or filesystem data. It is safe during background archive publication. */
    public static void requireHealthy(MinecraftServer server) throws IOException {
        var session = active;
        if (session == null || session.server != server || !supportedJar()) {
            throw new IOException("Carpet world file ownership was not established at startup");
        }
        String blocker = session.blocker.get();
        if (blocker != null) {
            throw new IOException("Carpet world file ownership was interrupted: " + blocker);
        }
        if (session.writers.get() != 0) {
            throw new IOException("A Scarpet filesystem operation is in flight");
        }
    }

    public static void unverified(String reason) {
        var session = active;
        if (session != null) {
            session.fail(reason);
        }
    }

    /** A disabled rule can leave state from earlier ticks that a native world restore cannot represent. */
    public static void observeCrystalCarpetRule(CarpetRule<?> rule) {
        var session = active;
        if (session != null && session.crystalCarpet
                && NativeModFiles.CRYSTAL_CARPET_ID.equals(rule.settingsManager().identifier())
                && CRYSTAL_CARPET_TRANSIENT_RULES.contains(rule.name()) && Boolean.TRUE.equals(rule.value())) {
            session.fail(crystalCarpetRuleBlocker(rule.name()));
        }
    }

    private static Session session(MinecraftServer server) throws IOException {
        var session = active;
        if (session == null || session.server != server || !server.isSameThread()) {
            throw new IOException("Carpet world cut requires the attached dedicated simulation thread");
        }
        return session;
    }

    private static Map<Path, ConfigVersion> selectSettings(Session session, boolean crystalCarpet, long deadline)
            throws IOException {
        var managers = new ArrayList<SettingsManager>();
        CarpetServer.forEachManager(managers::add);
        if (managers.size() > 64) {
            throw new IOException("Carpet settings managers exceeded the capture limit");
        }
        SettingsManager crystalManager = crystalCarpet ? crystalCarpetManager() : null;
        var settings = new HashMap<Path, ConfigVersion>();
        for (var manager : managers) {
            requireDeadline(deadline);
            if (!(manager instanceof SettingsOwner owner) || !manager.identifier().matches("[a-zA-Z0-9_-]+")) {
                throw new IOException("Carpet settings manager is missing its native file owner");
            }
            if (manager.identifier().equals(NativeModFiles.CRYSTAL_CARPET_ID) && manager != crystalManager) {
                throw new IOException("The cca world config lacks its reviewed native settings manager");
            }
            Path relative = Path.of(manager.identifier() + ".conf");
            if (settings.putIfAbsent(relative, owner.roe$configVersion(session.server, relative)) != null) {
                throw new IOException("Multiple native Carpet managers claim " + relative);
            }
        }
        if (!settings.containsKey(CARPET_CONF)) {
            throw new IOException("The global Carpet settings manager was unavailable");
        }
        if (crystalManager != null) {
            var config = settings.get(CRYSTAL_CARPET_CONF);
            if (config == null) {
                throw new IOException("The Crystal Carpet Addition manager did not claim cca.conf");
            }
            requireCrystalCarpetRules(crystalManager, config);
        }
        session.settingsPaths = Set.copyOf(settings.keySet());
        return settings;
    }

    private static SettingsManager crystalCarpetManager() throws IOException {
        SettingsManager selected = null;
        for (var extension : CarpetServer.extensions) {
            if (extension.getClass().getName().equals(CRYSTAL_CARPET_EXTENSION)) {
                if (selected != null) {
                    throw new IOException("Multiple Crystal Carpet Addition settings managers were registered");
                }
                selected = extension.extensionSettingsManager();
            }
        }
        if (selected == null || !selected.identifier().equals(NativeModFiles.CRYSTAL_CARPET_ID)) {
            throw new IOException("The Crystal Carpet Addition native settings manager was not registered");
        }
        return selected;
    }

    private static void requireCrystalCarpetRules(SettingsManager manager, ConfigVersion config) throws IOException {
        for (String name : CRYSTAL_CARPET_TRANSIENT_RULES) {
            var rule = manager.getCarpetRule(name);
            if (rule == null || rule.type() != Boolean.class || !Boolean.FALSE.equals(rule.defaultValue())) {
                throw new IOException("Crystal Carpet Addition rule registration could not be verified: " + name);
            }
            if (Boolean.TRUE.equals(rule.value()) || (config != null && config.booleanRule(rule, false))) {
                throw new IOException(crystalCarpetRuleBlocker(name));
            }
        }
    }

    private static String crystalCarpetRuleBlocker(String name) {
        return "Crystal Carpet Addition rule has no restart owner and was enabled: " + name;
    }

    private static boolean requireSupportedScarpet(Session session, Map<Path, ConfigVersion> settings) throws IOException {
        var script = CarpetServer.scriptServer;
        if (script == null || script.server != session.server || script.globalHost == null || script.events == null
                || script.stopAll || script.tickDepth != 0 || !script.events.customEvents.isEmpty()
                || script.globalHost.taskCount() != 0 || !script.globalHost.getUserList().isEmpty()) {
            throw new IOException("Scarpet VM still has active apps, tasks, or events without a restart owner");
        }
        if (!(((Object) script.globalHost) instanceof ScriptHostAccess host)) {
            throw new IOException("The global Scarpet host cannot be inspected");
        }
        for (var data : host.roe$moduleData().entrySet()) {
            var state = data.getValue();
            if (data.getKey() != null || !state.globalFunctions.isEmpty() || !state.globalVariables.isEmpty()
                    || !state.functionImports.isEmpty() || !state.globalsImports.isEmpty() || !state.futureImports.isEmpty()) {
                throw new IOException("Scarpet global host retains interactive functions, variables, or imports");
            }
        }
        if (!script.modules.isEmpty()) {
            var fzsd = script.modules.get("fzsd_score");
            if (script.modules.size() != 1 || fzsd == null || session.topLevelApps != 1
                    || !isPinnedFzsdSource(session) || !FixedFzsdScore.isPinnedHost(fzsd)) {
                throw new IOException("Only the pinned fzsd_score Scarpet app has a verified restart owner");
            }
            var autoload = CarpetServer.settingsManager.getCarpetRule("scriptsAutoload");
            if (autoload == null || autoload.type() != Boolean.class || !CarpetSettings.scriptsAutoload
                    || !settings.get(CARPET_CONF).booleanRule(autoload, true)) {
                throw new IOException("The pinned fzsd_score app must load automatically after recovery");
            }
            return true;
        }
        if (!script.events.scheduledCalls.isEmpty()) {
            throw new IOException("Scarpet still has scheduled calls without a restart owner");
        }
        if (!CarpetEventServer.Event.getAllEvents(script, event -> !event.handler.inspectCurrentCalls().isEmpty()).isEmpty()) {
            throw new IOException("Scarpet still has registered event callbacks");
        }
        if (session.topLevelApps != 0
                && (CarpetSettings.scriptsAutoload
                    || !"false".equals(settings.get(CARPET_CONF).rules.get("scriptsAutoload")))) {
            throw new IOException("A staged Scarpet app would autoload and create unrestored runtime state");
        }
        return false;
    }

    private static boolean isPinnedFzsdSource(Session session) {
        byte[] bytes = session.scripts.get(FixedFzsdScore.SCRIPT);
        if (bytes == null) {
            return false;
        }
        try {
            return FixedFzsdScore.SOURCE_SHA256.equals(
                    HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)));
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException(failure);
        }
    }

    private static void requireDeadline(long deadline) throws IOException {
        if (System.nanoTime() - deadline >= 0) {
            throw new IOException("Carpet world file capture exceeded its time budget");
        }
    }

    public static Mutation beginMutation(String source) {
        var session = active;
        if (session == null) {
            return Mutation.INACTIVE;
        }
        session.writers.incrementAndGet();
        if (!session.server.isSameThread()) {
            session.fail("an off-thread Scarpet filesystem operation began");
        }
        return new Mutation(session, source);
    }

    public static void verifyNativeRead(Path path, byte[] contents) {
        var session = active;
        if (session == null || !session.server.isSameThread()) {
            return;
        }
        try {
            Path key = session.scriptKey(path);
            if (!Arrays.equals(contents, session.scripts.get(key))) {
                session.fail("Scarpet source changed outside an observed native writer");
            }
        } catch (IOException | RuntimeException error) {
            session.fail("Scarpet selected an unsupported source path");
        }
    }

    public static final class Mutation implements AutoCloseable {
        private static final Mutation INACTIVE = new Mutation(null, "");
        private final Session session;
        private final String source;
        private boolean finished;

        private Mutation(Session session, String source) {
            this.session = session;
            this.source = source;
        }

        /** Called after a successful native close or move, outside the backup cut. */
        public void success(Path... paths) {
            if (session == null || !session.server.isSameThread()) {
                return;
            }
            try {
                for (Path path : paths) {
                    var key = session.scriptKey(path);
                    var bytes = session.readPlain(path);
                    session.replace(key, bytes);
                }
                finished = true;
            } catch (IOException | RuntimeException error) {
                session.fail(source + " did not produce a verifiable world file");
            }
        }

        @Override
        public void close() {
            if (session == null) {
                return;
            }
            if (!finished) {
                session.fail(source + " failed or finished without native file proof");
            }
            session.writers.decrementAndGet();
        }
    }

    private static final class Session {
        private final MinecraftServer server;
        private final boolean crystalCarpet;
        private final Path root;
        private final Path scriptsRoot;
        private final Map<Path, byte[]> scripts = new HashMap<>();
        private final Set<Path> deleted = new HashSet<>();
        private final AtomicReference<String> blocker = new AtomicReference<>();
        private final AtomicInteger writers = new AtomicInteger();
        private volatile Set<Path> settingsPaths = Set.of();
        private long bytes;
        private int topLevelApps;

        private Session(MinecraftServer server, boolean crystalCarpet) {
            this.server = server;
            this.crystalCarpet = crystalCarpet;
            root = server.getWorldPath(LevelResource.ROOT).toAbsolutePath().normalize();
            scriptsRoot = root.resolve(SCRIPTS);
        }

        private void fail(String reason) {
            blocker.compareAndSet(null, reason);
        }

        private void readStartup() throws IOException {
            if (Files.notExists(scriptsRoot, LinkOption.NOFOLLOW_LINKS)) {
                return;
            }
            if (!Files.isDirectory(scriptsRoot, LinkOption.NOFOLLOW_LINKS)
                    || !scriptsRoot.toRealPath().equals(scriptsRoot)) {
                throw new IOException("No plain Scarpet world scripts directory");
            }
            try (var entries = Files.walk(scriptsRoot)) {
                var iterator = entries.iterator();
                int visited = 0;
                while (iterator.hasNext()) {
                    var path = iterator.next();
                    if (++visited > 2 * MAX_FILES) {
                        throw new IOException("Scarpet startup file tree exceeded its entry limit");
                    }
                    if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
                        var value = readPlain(path);
                        if (value == null) {
                            throw new IOException("Scarpet startup source changed while it was read");
                        }
                        replace(scriptKey(path), value);
                    } else if (!path.toRealPath().equals(path)) {
                        throw new IOException("Scarpet scripts directory is linked");
                    }
                }
            }
        }

        private Path scriptKey(Path input) throws IOException {
            if (!input.getFileSystem().equals(root.getFileSystem())) {
                throw new IOException("Scarpet zip filesystem is outside the supported writer set");
            }
            Path absolute = input.toAbsolutePath().normalize();
            if (!absolute.startsWith(scriptsRoot) || absolute.equals(scriptsRoot)) {
                throw new IOException("Scarpet writer escaped the world scripts directory");
            }
            return root.relativize(absolute);
        }

        private byte[] readPlain(Path path) throws IOException {
            Path absolute = path.toAbsolutePath().normalize();
            Path parent = absolute.getParent();
            boolean absent = Files.notExists(absolute, LinkOption.NOFOLLOW_LINKS);
            if (absent) {
                // Native delete_file can legitimately run before the app creates its data directory.
                while (parent != null && Files.notExists(parent, LinkOption.NOFOLLOW_LINKS)) {
                    parent = parent.getParent();
                }
            }
            if (parent == null || !Files.isDirectory(parent, LinkOption.NOFOLLOW_LINKS)
                    || !parent.toRealPath().equals(parent)) {
                throw new IOException("Scarpet path has an unverified parent");
            }
            if (absent) {
                return null;
            }
            if (!Files.isRegularFile(absolute, LinkOption.NOFOLLOW_LINKS) || Files.size(absolute) > MAX_FILE_BYTES) {
                throw new IOException("Scarpet file exceeded its limit or was not a plain file");
            }
            try (var stream = Files.newInputStream(absolute, LinkOption.NOFOLLOW_LINKS)) {
                byte[] value = stream.readNBytes(MAX_FILE_BYTES + 1);
                if (value.length > MAX_FILE_BYTES) {
                    throw new IOException("Scarpet file grew past its limit");
                }
                return value;
            }
        }

        private void replace(Path key, byte[] value) throws IOException {
            var old = scripts.get(key);
            long newBytes = bytes - (old == null ? 0 : old.length) + (value == null ? 0 : value.length);
            if (newBytes > MAX_SCRIPT_BYTES || old == null && !deleted.contains(key)
                    && scripts.size() + deleted.size() >= MAX_FILES) {
                throw new IOException("Scarpet world file journal exceeded its limit");
            }
            if (key.getNameCount() == 2 && key.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".sc")) {
                topLevelApps += (value == null ? 0 : 1) - (old == null ? 0 : 1);
            }
            if (value == null) {
                scripts.remove(key);
                deleted.add(key);
            } else {
                scripts.put(key, value);
                deleted.remove(key);
            }
            bytes = newBytes;
        }
    }
}
