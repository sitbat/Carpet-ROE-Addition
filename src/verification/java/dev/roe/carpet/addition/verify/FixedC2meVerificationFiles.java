package dev.roe.carpet.addition.verify;

import dev.roe.carpet.addition.checkpoint.storage.NativeCutDeadline;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import net.minecraft.server.MinecraftServer;

/** Adapts the optional, separately compiled verification mod without a GCA build dependency. */
record FixedC2meVerificationFiles(Map<Path, byte[]> present, Set<Path> absent, Set<String> unclaimed) {
    private static final String ADAPTER = "dev.roe.checkpoint.verify.NativeAuxVerification";
    private static final Path GCA_CONFIG = Path.of("serverconfig", "guglecarpetaddition");
    private static final Path AMS_LOADERS = Path.of("carpetamsaddition", "block_chunkloader.json");

    static FixedC2meVerificationFiles capture(MinecraftServer server, Set<String> residents, long deadline) throws Exception {
        NativeCutDeadline.require(deadline, "fixture configuration binding");
        Class<?> adapter;
        try {
            adapter = Class.forName(ADAPTER);
        } catch (ClassNotFoundException missing) {
            if (!residents.isEmpty()) {
                throw new IOException("The resident roster requires the verification mod", missing);
            }
            return new FixedC2meVerificationFiles(Map.of(), Set.of(), Set.of());
        }
        try {
            NativeCutDeadline.require(deadline, "fixture configuration owner");
            var snapshot = adapter.getMethod("capture", MinecraftServer.class, Set.class).invoke(null, server, residents);
            NativeCutDeadline.require(deadline, "fixture configuration owner");
            Class<?> type = snapshot.getClass();
            Map<?, ?> files = (Map<?, ?>) type.getMethod("files").invoke(snapshot);
            Set<?> absent = (Set<?>) type.getMethod("absentFiles").invoke(snapshot);
            Set<?> unclaimed = (Set<?>) type.getMethod("unclaimedWriters").invoke(snapshot);
            var copies = new LinkedHashMap<Path, byte[]>();
            for (var entry : files.entrySet()) {
                NativeCutDeadline.require(deadline, "fixture configuration payload");
                copies.put((Path) entry.getKey(), ((byte[]) entry.getValue()).clone());
            }
            return new FixedC2meVerificationFiles(Map.copyOf(copies),
                    absent.stream().map(Path.class::cast).collect(java.util.stream.Collectors.toUnmodifiableSet()),
                    unclaimed.stream().map(String.class::cast).collect(java.util.stream.Collectors.toUnmodifiableSet()));
        } catch (InvocationTargetException failure) {
            throw new IOException("A native fixture configuration owner refused the cut", failure.getCause());
        }
    }

    void write(Path stage) throws IOException {
        for (Path relative : absent) {
            if (present.containsKey(relative)) {
                throw new IOException("Competing configuration results for " + relative);
            }
            var path = safeTarget(stage, relative);
            Files.deleteIfExists(path);
        }
        for (var entry : present.entrySet()) {
            var path = safeTarget(stage, entry.getKey());
            Files.createDirectories(path.getParent());
            Files.write(path, entry.getValue());
            if (!java.util.Arrays.equals(entry.getValue(), Files.readAllBytes(path))) {
                throw new IOException("Fixture configuration readback differs for " + entry.getKey());
            }
        }
    }

    private static Path safeTarget(Path stage, Path relative) throws IOException {
        Path path = stage.resolve(relative).normalize();
        if (relative.isAbsolute() || relative.getNameCount() == 0 || !relative.equals(relative.normalize())
                || !path.startsWith(stage) || path.equals(stage)
                || !(relative.getNameCount() == 1 && relative.toString().endsWith(".conf")
                || relative.startsWith(GCA_CONFIG) || relative.equals(AMS_LOADERS))) {
            throw new IOException("Unexpected fixture configuration path " + relative);
        }
        for (Path current = path; !current.equals(stage); current = current.getParent()) {
            if (Files.exists(current, LinkOption.NOFOLLOW_LINKS)
                    && !current.toAbsolutePath().equals(current.toRealPath())) {
                throw new IOException("A fixture configuration path is redirected: " + relative);
            }
        }
        return path;
    }
}
