package dev.roe.carpet.addition.checkpoint.storage;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.metadata.ModOrigin;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.storage.LevelResource;

/** World-only exclusion proof for specifically reviewed, pinned server mods. */
public final class FixedExternalModSources {
    private static final int MAX_TRANSMIT_ENTRIES = 8192;
    private static final Pattern SERVUX_CONFIG_TEMP = Pattern.compile(
            "[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}\\.tmp", Pattern.CASE_INSENSITIVE);
    private static final Map<String, Pin> PINS = Map.of(
            "servercore", new Pin("1.5.20+26.3", 901416,
                    "62fba7c2c7915b73f68af9cfa3a616473dd58865dc5c213b46ddd678b1aa9065"),
            "lithium", new Pin("0.26.3+mc26.3", 919892,
                    "103b6aab3932f119155565254a3f33b1be0da26b9bf7a5eec24851542144fc78"),
            "zconfig", new Pin("1.0.0+26.x", 405423,
                    "b48151a35cc495bcb612a3c400770cdce5b4ad1302e072407acacd34a765ebe8"),
            "zfastnoise", new Pin("1.1.2+26.3", 45725,
                    "cf2ddf3bac3d7b0a102649d11bd13e3e3ac99b18dfa435e9335e4abff266ccf8"),
            "servux", new Pin("0.12.2+feedbackfix.1.uuidfix.1", 928610,
                    "da0aab261a62c2fd1d3c8ef7a0368abb93075f349817de3b40b1586d3582f1e9"));
    private static Startup active;

    private FixedExternalModSources() {}

    private record Pin(String version, int size, String sha256) {}

    private record Artifact(Path path, Pin pin) {}

    private record Startup(MinecraftServer server, Plan plan, Exception failure) {}

    /** Bind the package proof to this actual process before gameplay begins. */
    public static void attach(MinecraftServer server) {
        if (!server.isDedicatedServer()) {
            return;
        }
        try {
            var plan = collect(server);
            plan.checkPackages(System.nanoTime() + 5_000_000_000L, () -> true);
            active = new Startup(server, plan, null);
        } catch (IOException | RuntimeException failure) {
            active = new Startup(server, null, failure);
        }
    }

    public static void detach(MinecraftServer server) {
        if (active != null && active.server == server) {
            active = null;
        }
    }

    /** Collect only immutable names and paths at acquisition. The plan does not yet authorize capture. */
    public static Plan plan(MinecraftServer server) throws IOException {
        if (!server.isSameThread() || !server.isDedicatedServer()) {
            throw invalid("the acquisition requires the dedicated server thread");
        }
        var startup = active;
        if (startup == null || startup.server != server) {
            throw invalid("the startup package proof is unavailable");
        }
        if (startup.failure != null) {
            throw new IOException(startup.failure.getMessage(), startup.failure);
        }
        var bound = startup.plan;
        return new Plan(server, bound.cwd, bound.fabricGameDirectory, bound.fabricConfigDirectory,
                bound.world, bound.artifacts);
    }

    private static Plan collect(MinecraftServer server) throws IOException {
        var loader = FabricLoader.getInstance();
        var artifacts = new HashMap<String, Artifact>();
        for (var entry : PINS.entrySet()) {
            String id = entry.getKey();
            Pin pin = entry.getValue();
            var loaded = loader.getModContainer(id);
            if (loaded.isEmpty()) {
                continue;
            }
            var mod = loaded.orElseThrow();
            var origin = mod.getOrigin();
            if (mod.getContainingMod().isPresent() || origin.getKind() != ModOrigin.Kind.PATH
                    || origin.getPaths().size() != 1
                    || !pin.version.equals(mod.getMetadata().getVersion().getFriendlyString())) {
                throw invalid(id + " is not the reviewed top-level package and version");
            }
            artifacts.put(id, new Artifact(absolute(origin.getPaths().getFirst()), pin));
        }
        return new Plan(server, absolute(Path.of("")), absolute(loader.getGameDir()),
                absolute(loader.getConfigDir()), absolute(server.getWorldPath(LevelResource.ROOT)), Map.copyOf(artifacts));
    }

    public static final class Plan {
        private final MinecraftServer server;
        private final Path cwd;
        private final Path fabricGameDirectory;
        private final Path fabricConfigDirectory;
        private final Path world;
        private final Map<String, Artifact> artifacts;

        private Plan(MinecraftServer server, Path cwd, Path fabricGameDirectory, Path fabricConfigDirectory,
                     Path world, Map<String, Artifact> artifacts) {
            this.server = server;
            this.cwd = cwd;
            this.fabricGameDirectory = fabricGameDirectory;
            this.fabricConfigDirectory = fabricConfigDirectory;
            this.world = world;
            this.artifacts = artifacts;
        }

        public boolean needsPreparation() {
            return !artifacts.isEmpty();
        }

        /** True only for a candidate that must still pass worker preparation. */
        public boolean claims(String id) {
            return artifacts.containsKey(id);
        }

        public Prepared prepare(long deadline, BooleanSupplier eligible) throws IOException {
            return new Prepared(this, check(deadline, eligible));
        }

        /** The cut consumes only this request's already prepared proof. */
        public void requirePrepared(Prepared prepared) throws IOException {
            if (!server.isSameThread()) {
                throw invalid("owner handoff requires the simulation thread");
            }
            if (needsPreparation() && (prepared == null || prepared.plan != this)) {
                throw invalid("the external owners are not prepared");
            }
        }

        private Map<Path, Identity> check(long deadline, BooleanSupplier eligible) throws IOException {
            if (server.isSameThread()) {
                throw invalid("physical checks require a worker thread");
            }
            if (!needsPreparation()) {
                return Map.of();
            }
            checkDeadline(deadline, eligible);
            var anchors = new HashMap<Path, Identity>();
            if (!cwd.equals(world.getParent()) || !cwd.equals(fabricGameDirectory)) {
                throw invalid("the server and world do not have the reviewed top-level layout");
            }
            var expectedConfig = cwd.resolve("config");
            if (!expectedConfig.equals(fabricConfigDirectory)) {
                throw invalid("the Fabric configuration path is outside the reviewed layout");
            }
            requireAnchor(cwd, anchors);
            requireAnchor(world, anchors);
            checkPackages(deadline, eligible);

            // ServerCore and Lithium only write these mod settings outside the world.
            if (claims("servercore")) {
                fixedOutput(expectedConfig.resolve("servercore/config.yml"), anchors);
                fixedOutput(expectedConfig.resolve("servercore/optimizations.yml"), anchors);
            }
            if (claims("lithium")) {
                fixedOutput(expectedConfig.resolve("lithium.properties"), anchors);
            }
            if (claims("zfastnoise")) {
                if (!claims("zconfig")) {
                    throw invalid("ZFastNoise has no pinned ZConfig dependency");
                }
                fixedOutput(expectedConfig.resolve("zfastnoise.mixin.toml"), anchors);
            }
            if (claims("servux")) {
                // Servux uses the vanilla world path's parent, with cwd as its only fallback.
                fixedOutput(expectedConfig.resolve("servux.json"), anchors);
                fixedOutput(expectedConfig.resolve("servux.json.tmp"), anchors);
                inspectServuxDirectory(expectedConfig, anchors, deadline, eligible, false);
                inspectServuxDirectory(cwd.resolve("schematics"), anchors, deadline, eligible, true);
            }
            for (var entry : anchors.entrySet()) {
                checkDeadline(deadline, eligible);
                if (!entry.getValue().equals(identity(attributes(entry.getKey())))) {
                    throw invalid("an owned directory was replaced during validation");
                }
            }
            return Map.copyOf(anchors);
        }

        private void checkPackages(long deadline, BooleanSupplier eligible) throws IOException {
            for (var entry : artifacts.entrySet()) {
                checkPackage(entry.getKey(), entry.getValue(), deadline, eligible);
            }
        }

        private void fixedOutput(Path file, Map<Path, Identity> anchors) throws IOException {
            if (externalDirectory(file.getParent(), anchors)) {
                checkExternalEntry(file, false);
            }
        }

        private void inspectServuxDirectory(Path dir, Map<Path, Identity> anchors, long deadline,
                                            BooleanSupplier eligible, boolean schematics) throws IOException {
            if (!externalDirectory(dir, anchors)) {
                return;
            }
            // Schematic outputs have one sanitized or generated file name. JSON writes also have a UUID fallback.
            try (var entries = Files.newDirectoryStream(dir)) {
                int count = 0;
                for (var child : entries) {
                    checkDeadline(deadline, eligible);
                    if (++count > MAX_TRANSMIT_ENTRIES) {
                        throw invalid("Servux external directory validation exceeded its entry budget");
                    }
                    if (schematics || SERVUX_CONFIG_TEMP.matcher(child.getFileName().toString()).matches()) {
                        checkExternalEntry(child, schematics);
                    }
                }
            }
        }

        private boolean externalDirectory(Path dir, Map<Path, Identity> anchors) throws IOException {
            Path prefix = cwd;
            checkOutsideWorld(dir);
            for (var component : cwd.relativize(dir)) {
                prefix = prefix.resolve(component);
                var info = externalAttributes(prefix);
                if (info == null) {
                    return false;
                }
                if (!info.isDirectory()) {
                    throw invalid("an external directory path is not a directory: " + cwd.relativize(prefix));
                }
                anchors.put(prefix, identity(info));
            }
            return true;
        }

        private void checkExternalEntry(Path path, boolean allowDirectory) throws IOException {
            var info = externalAttributes(path);
            if (info == null || allowDirectory && info.isDirectory()) {
                return;
            }
            if (!info.isRegularFile()) {
                throw invalid("an external output is not a regular file: " + cwd.relativize(path));
            }
            if (path.getFileSystem().supportedFileAttributeViews().contains("unix")) {
                var count = (Number) Files.getAttribute(path, "unix:nlink", LinkOption.NOFOLLOW_LINKS);
                if (count.longValue() != 1) {
                    throw invalid("an external output has other hard links: " + cwd.relativize(path));
                }
            }
        }

        private BasicFileAttributes externalAttributes(Path path) throws IOException {
            checkOutsideWorld(path);
            BasicFileAttributes info;
            try {
                info = attributes(path);
            } catch (NoSuchFileException absent) {
                return null;
            }
            if (info.isSymbolicLink()) {
                throw invalid("an external writer path was redirected: " + cwd.relativize(path));
            }
            var physical = path.toRealPath();
            checkOutsideWorld(physical);
            if (!physical.equals(path)) {
                throw invalid("an external writer path was redirected: " + cwd.relativize(path));
            }
            return info;
        }

        private void checkOutsideWorld(Path path) throws IOException {
            if (path.startsWith(world) || world.startsWith(path)) {
                throw invalid("an external writer path overlaps the live world");
            }
            if (!path.startsWith(cwd)) {
                throw invalid("an external writer path escaped the reviewed server root");
            }
        }
    }

    public static final class Prepared {
        private final Plan plan;
        private final Map<Path, Identity> anchors;

        private Prepared(Plan plan, Map<Path, Identity> anchors) {
            this.plan = plan;
            this.anchors = anchors;
        }

        public void validateBeforePublish(long deadline, BooleanSupplier eligible) throws IOException {
            var checked = plan.check(deadline, eligible);
            if (!checked.entrySet().containsAll(anchors.entrySet())) {
                throw invalid("a world or external writer directory changed after preparation");
            }
        }
    }

    private record Identity(Object fileKey, FileTime creation) {}

    private static Identity identity(BasicFileAttributes info) {
        return new Identity(info.fileKey(), info.creationTime());
    }

    private static void requireAnchor(Path path, Map<Path, Identity> anchors) throws IOException {
        var info = attributes(path);
        if (!info.isDirectory() || info.isSymbolicLink() || !path.equals(path.toRealPath())) {
            throw invalid("a server or world directory was redirected");
        }
        anchors.put(path, identity(info));
    }

    private static void checkPackage(String id, Artifact artifact, long deadline, BooleanSupplier eligible) throws IOException {
        var path = artifact.path;
        var info = attributes(path);
        if (!info.isRegularFile() || !path.equals(path.toRealPath()) || info.size() != artifact.pin.size) {
            throw invalid(id + " does not match the pinned package SHA-256");
        }
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
        int remaining = artifact.pin.size;
        try (var input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            byte[] buffer = new byte[32 * 1024];
            for (int count; (count = input.read(buffer)) != -1;) {
                checkDeadline(deadline, eligible);
                remaining -= count;
                if (remaining < 0) {
                    throw invalid(id + " changed size during package validation");
                }
                digest.update(buffer, 0, count);
            }
        }
        var after = attributes(path);
        if (remaining != 0 || after.size() != info.size() || !identity(info).equals(identity(after))
                || !info.lastModifiedTime().equals(after.lastModifiedTime()) || !path.equals(path.toRealPath())
                || !artifact.pin.sha256.equals(HexFormat.of().formatHex(digest.digest()))) {
            throw invalid(id + " does not match the pinned package SHA-256");
        }
    }

    private static void checkDeadline(long deadline, BooleanSupplier eligible) throws InterruptedIOException {
        if (!eligible.getAsBoolean() || System.nanoTime() - deadline >= 0) {
            throw new InterruptedIOException("External mod checks were cancelled or reached the deadline");
        }
    }

    private static BasicFileAttributes attributes(Path path) throws IOException {
        return Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
    }

    private static Path absolute(Path path) {
        return path.toAbsolutePath().normalize();
    }

    private static IOException invalid(String reason) {
        return new IOException("External world-only mod coverage: " + reason);
    }
}
