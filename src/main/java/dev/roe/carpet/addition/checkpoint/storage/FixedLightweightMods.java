package dev.roe.carpet.addition.checkpoint.storage;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.ModContainer;
import net.fabricmc.loader.api.metadata.ModOrigin;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.chunk.ChunkGeneratorStructureState;
import net.minecraft.world.level.storage.LevelResource;

/** Per-server owner checks for reviewed binary distributions with no extra archive files. */
final class FixedLightweightMods {
    private static final LinkOption NO_LINKS = LinkOption.NOFOLLOW_LINKS;
    private static final String QUICK_SHULKER = "quickshulker";
    private static final String SPARK = "spark";
    private static final String MODERNFIX = "modernfix";
    private static final String MODERNFIX_PROFILER = "modernfix.allowSparkProfiling";
    private static final String SPARK_ATTACHER_DUMP = "me.lucko.spark.lib.bytebuddy.agent.attacher.dump";
    private static final int MAX_EXTERNAL_ENTRIES = 4096;
    private static final Map<String, String> REVIEWED =
            Map.of("appleskin", "cb05087c39f0d860611aa1fae7cf63560214d1b71378a7c903c18dc370b5c3ce",
                    "fabric-language-kotlin", "fbdbf5286ab9d65fedb49e6e01c15e338ae303eb7b9d8c7423d0a9bcfe526ef9",
                    "fabricproxy-lite", "dca0d05685afaa25d554372ad118d90b6b27f85ded93e6db0b85d822aa29342a",
                    "jade", "4899d6c60afa2af859b3a7e0824d0ef6b404f26458f831e3d877faa36be9af1c",
                    "peek", "3dec36a8df8d40c6e981b483d83b28a211ddd02adcfdf3ff41f5861ecd9096ba",
                    QUICK_SHULKER, "396b82aadc54408601fcd3464de8901d46d707ce2b5e98909992762b7add8734",
                    SPARK, "3fc00663caa542b1e78333730609b4eb2568326628e3666a3938ad58cbc9acc6",
                    MODERNFIX, "f340fff04132ae9b60eae494d2de4cd177d436da8c0e525d6bd8f5b15ed141b5");

    private enum Kind { FILE, DIRECTORY, TREE }
    private record External(Path path, Kind kind) {}
    private record Source(List<External> files, String refusal) {}

    private final Path world;
    private final String jvmTmp = System.getProperty("java.io.tmpdir");
    private final Map<String, Source> sources;

    private FixedLightweightMods(Path world, Map<String, Source> sources) {
        this.world = world;
        this.sources = Map.copyOf(sources);
    }

    static FixedLightweightMods inspect(MinecraftServer server) {
        var loader = FabricLoader.getInstance();
        Path world = absolute(server.getWorldPath(LevelResource.ROOT));
        Map<String, Source> sources = new HashMap<>();
        for (String id : REVIEWED.keySet()) {
            loader.getModContainer(id).ifPresent(mod -> sources.put(id, inspect(loader, world, mod)));
        }
        return new FixedLightweightMods(world, sources);
    }

    boolean reviewed(String id) {
        return REVIEWED.containsKey(id);
    }

    String refusal(String id, MinecraftServer server) {
        Source source = sources.get(id);
        if (source == null) {
            return "startup evidence is missing";
        }
        if (source.refusal() != null) {
            return source.refusal();
        }
        if (SPARK.equals(id) && sparkRootChanged()) {
            return "its temporary path is outside the reviewed configuration";
        }
        if (MODERNFIX.equals(id) && enabledSinceLaunch(MODERNFIX_PROFILER)) {
            return "its optional launch profiler is unreviewed";
        }
        if (QUICK_SHULKER.equals(id)) {
            for (var player : server.getPlayerList().getPlayers()) {
                if (player.containerMenu != player.inventoryMenu || !player.inventoryMenu.getCarried().isEmpty()) {
                    return "a player's open menu or cursor can contain transient items";
                }
            }
        }
        return null;
    }

    void requireCutState(MinecraftServer server) throws IOException {
        for (String id : List.of(QUICK_SHULKER, SPARK, MODERNFIX)) {
            if (sources.containsKey(id)) {
                String failure = refusal(id, server);
                if (failure != null) {
                    throw new IOException(id + ": " + failure);
                }
            }
        }
    }

    private static Source refused(String reason) {
        return new Source(List.of(), reason);
    }

    private static Source inspect(FabricLoader loader, Path world, ModContainer mod) {
        String id = mod.getMetadata().getId();
        try {
            if (mod.getContainingMod().isPresent() || mod.getOrigin().getKind() != ModOrigin.Kind.PATH
                    || mod.getOrigin().getPaths().size() != 1) {
                return refused("its origin is not one top-level JAR");
            }
            Path origin = absolute(mod.getOrigin().getPaths().getFirst());
            if (!Files.isRegularFile(origin, NO_LINKS) || !origin.toRealPath().equals(origin)
                    || !FixedC2meDistribution.verifyJar(mod, REVIEWED.get(id))) {
                return refused("its loaded JAR does not match the reviewed SHA-256");
            }
            var external = externalFiles(loader, mod);
            for (External path : external) {
                requireOutside(world, path, Long.MAX_VALUE, () -> true);
            }
            return new Source(List.copyOf(external), null);
        } catch (IOException | RuntimeException | LinkageError error) {
            return refused(error.getMessage() == null ? "startup evidence failed" : error.getMessage());
        }
    }

    private static List<External> externalFiles(FabricLoader loader, ModContainer mod) throws IOException {
        var config = loader.getConfigDir();
        var id = mod.getMetadata().getId();
        return switch (id) {
            case "appleskin", "fabric-language-kotlin" -> List.of();
            case "fabricproxy-lite" -> List.of(new External(config.resolve("FabricProxy-Lite.toml"), Kind.FILE));
            case "jade" -> {
                requireProviders(loader, mod, "jade");
                yield List.of(new External(config.resolve("jade"), Kind.TREE),
                        new External(Path.of("logs", "JadeErrorOutput.txt"), Kind.FILE));
            }
            case "peek" -> List.of(new External(config.resolve("peek"), Kind.TREE));
            case QUICK_SHULKER -> {
                requireProviders(loader, mod, QUICK_SHULKER);
                yield List.of(new External(config.resolve("quickshulkerconfig.json5"), Kind.FILE));
            }
            case SPARK -> {
                if (enabledSinceLaunch("spark.useOsTmpDir") || configuredSinceLaunch(SPARK_ATTACHER_DUMP)
                        || System.getenv("ASPROF_COMMAND") != null) {
                    throw new IOException("Spark uses an explicit native command or an alternate diagnostic destination");
                }
                String jvmTmp = System.getProperty("java.io.tmpdir");
                if (jvmTmp == null || jvmTmp.isBlank()) {
                    throw new IOException("its JVM temporary directory is unavailable");
                }
                Path sparkConfig = config.resolve("spark");
                if (sparkConfig.toString().contains(",")) {
                    throw new IOException("Spark's directory contains a native command separator");
                }
                yield List.of(new External(sparkConfig, Kind.TREE),
                        new External(Path.of(jvmTmp).toRealPath(), Kind.DIRECTORY));
            }
            case MODERNFIX -> {
                if (enabledSinceLaunch(MODERNFIX_PROFILER)) {
                    throw new IOException("its optional launch profiler is unreviewed");
                }
                requireModernFixWithoutStrongholdWriter();
                yield List.of(new External(Path.of("config", "modernfix-mixins.properties"), Kind.FILE),
                        new External(loader.getGameDir().resolve("spark-modernfix"), Kind.TREE));
            }
            default -> throw new IOException("no startup review for this mod");
        };
    }

    private static void requireProviders(FabricLoader loader, ModContainer expected, String entrypoint) throws IOException {
        for (var entry : loader.getEntrypointContainers(entrypoint, Object.class)) {
            if (entry.getProvider() != expected) {
                throw new IOException("unreviewed " + entrypoint + " provider " + entry.getProvider().getMetadata().getId());
            }
        }
    }

    private static void requireModernFixWithoutStrongholdWriter() throws IOException {
        if (!FixedC2meDistribution.enabled()) {
            throw new IOException("ModernFix requires the reviewed C2ME distribution");
        }
        try {
            var duck = Class.forName("org.embeddedt.modernfix.duck.IChunkGenerator", false,
                    FixedLightweightMods.class.getClassLoader());
            if (duck.isAssignableFrom(ChunkGeneratorStructureState.class)) {
                throw new IOException("ModernFix can write mfix_stronghold_cache_v2.nbt in world dimensions");
            }
        } catch (ClassNotFoundException error) {
            throw new IOException("Could not verify the transformed ModernFix chunk generator", error);
        }
    }

    void validateExternalRoots(long deadline, java.util.function.BooleanSupplier eligible) throws IOException {
        for (var entry : sources.entrySet()) {
            Source source = entry.getValue();
            if (source.refusal() != null) {
                continue;
            }
            if (SPARK.equals(entry.getKey()) && sparkRootChanged()) {
                throw new IOException("Spark selected an unreviewed temporary path");
            }
            if (SPARK.equals(entry.getKey())
                    && !source.files().getLast().path().equals(Path.of(jvmTmp).toRealPath())) {
                throw new IOException("Spark's temporary directory changed after startup");
            }
            if (MODERNFIX.equals(entry.getKey()) && enabledSinceLaunch(MODERNFIX_PROFILER)) {
                throw new IOException("ModernFix's optional launch profiler is unreviewed");
            }
            for (External path : source.files()) {
                requireOutside(world, path, deadline, eligible);
            }
        }
    }

    private boolean sparkRootChanged() {
        return enabledSinceLaunch("spark.useOsTmpDir") || configuredSinceLaunch(SPARK_ATTACHER_DUMP)
                || !java.util.Objects.equals(jvmTmp, System.getProperty("java.io.tmpdir"));
    }

    private static final class LaunchArguments {
        private static final List<String> VALUES = List.copyOf(ManagementFactory.getRuntimeMXBean().getInputArguments());
    }

    private static boolean enabledSinceLaunch(String property) {
        return Boolean.getBoolean(property) || LaunchArguments.VALUES.stream().anyMatch(argument ->
                argument.equalsIgnoreCase("-D" + property + "=true"));
    }

    private static boolean configuredSinceLaunch(String property) {
        return System.getProperty(property) != null || LaunchArguments.VALUES.stream().anyMatch(argument ->
                argument.equals("-D" + property) || argument.startsWith("-D" + property + "="));
    }

    private static void requireOutside(Path world, External external, long deadline,
                                       java.util.function.BooleanSupplier eligible) throws IOException {
        Path path = absolute(external.path());
        if (path.startsWith(world) || world.startsWith(path)) {
            throw new IOException("external path overlaps the world: " + path.getFileName());
        }
        var parents = new ArrayList<Path>();
        for (Path current = path; current != null; current = current.getParent()) {
            parents.add(current);
        }
        boolean present = false;
        for (Path current : parents.reversed()) {
            requireTime(deadline, eligible);
            try {
                var attributes = Files.readAttributes(current, BasicFileAttributes.class, NO_LINKS);
                boolean directory = !current.equals(path) || external.kind() != Kind.FILE;
                if ((directory ? !attributes.isDirectory() : !attributes.isRegularFile())
                        || !current.toRealPath().equals(current)) {
                    throw new IOException("non-physical external path: " + path.getFileName());
                }
                present = current.equals(path);
            } catch (NoSuchFileException absent) {
                break;
            }
        }
        if (!present && external.kind() == Kind.DIRECTORY) {
            throw new IOException("external directory is unavailable: " + path.getFileName());
        }
        if (present && external.kind() == Kind.TREE) {
            Files.walkFileTree(path, new SimpleFileVisitor<>() {
                private int entries;

                private FileVisitResult physical(Path child, BasicFileAttributes attributes) throws IOException {
                    requireTime(deadline, eligible);
                    if (++entries > MAX_EXTERNAL_ENTRIES || (!attributes.isDirectory() && !attributes.isRegularFile())
                            || !child.toRealPath().equals(child)) {
                        throw new IOException("unreviewed entry in external directory: " + path.getFileName());
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                    return physical(dir, attrs);
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                    return physical(file, attrs);
                }
            });
        }
    }

    private static void requireTime(long deadline, java.util.function.BooleanSupplier eligible) throws IOException {
        if (!eligible.getAsBoolean() || deadline != Long.MAX_VALUE && System.nanoTime() - deadline >= 0) {
            throw new IOException("External mod-root verification expired or was cancelled");
        }
    }

    private static Path absolute(Path path) {
        return path.toAbsolutePath().normalize();
    }
}
