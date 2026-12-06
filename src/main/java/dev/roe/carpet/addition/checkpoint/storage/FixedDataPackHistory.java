package dev.roe.carpet.addition.checkpoint.storage;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.storage.LevelResource;

/** Preserve the administrator's archived datapacks already in the sealed world. */
final class FixedDataPackHistory {
    private static final Path ROOT = Path.of(".roe-datapack-backups");
    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,159}");
    private static final LinkOption NO_LINKS = LinkOption.NOFOLLOW_LINKS;

    private FixedDataPackHistory() {}

    static boolean owns(Path file) {
        if (file.getNameCount() != 3 || !file.startsWith(ROOT)
                || !NAME.matcher(file.getName(1).toString()).matches()) {
            return false;
        }
        String name = file.getFileName().toString();
        return name.endsWith(".zip") && NAME.matcher(name).matches();
    }

    static void verify(MinecraftServer server, SealedWorldBaseline baseline, Set<Path> expected,
                       long deadline, BooleanSupplier eligible) throws IOException {
        Path world = server.getWorldPath(LevelResource.ROOT).toAbsolutePath().normalize();
        Path root = world.resolve(ROOT);
        var remaining = new HashSet<>(expected);
        if (!Files.notExists(root, NO_LINKS)) {
            if (!Files.isDirectory(root, NO_LINKS) || !root.toRealPath().equals(root)) {
                throw new IOException("The archived datapack directory is linked or unavailable");
            }
            try (var paths = Files.walk(root, 2)) {
                var entries = paths.iterator();
                while (entries.hasNext()) {
                    Path entry = entries.next();
                    check(deadline, eligible);
                    Path relative = world.relativize(entry);
                    if (Files.isDirectory(entry, NO_LINKS)) {
                        if (!entry.equals(root) && (relative.getNameCount() != 2
                                || !NAME.matcher(relative.getFileName().toString()).matches())) {
                            throw new IOException("Unexpected archived datapack directory: " + relative);
                        }
                        continue;
                    }
                    if (!remaining.remove(relative) || !Files.isRegularFile(entry, NO_LINKS)) {
                        throw changed(relative);
                    }
                    var digest = digest();
                    long length = 0;
                    try (var input = Files.newInputStream(entry, NO_LINKS)) {
                        byte[] buffer = new byte[65536];
                        for (int size; (size = input.read(buffer)) != -1;) {
                            check(deadline, eligible);
                            digest.update(buffer, 0, size);
                            length += size;
                        }
                    }
                    baseline.requireExactFile(relative, length, HexFormat.of().formatHex(digest.digest()),
                            "An archived datapack changed since startup");
                }
            } catch (java.io.UncheckedIOException failure) {
                throw failure.getCause();
            }
        }
        if (!remaining.isEmpty()) {
            throw changed(remaining.iterator().next());
        }
    }

    private static IOException changed(Path path) {
        return new IOException("The archived datapack inventory changed since startup: " + path);
    }

    private static void check(long deadline, BooleanSupplier eligible) throws IOException {
        NativeCutDeadline.require(deadline, "archived datapack validation");
        if (!eligible.getAsBoolean()) {
            throw new IOException("Archived datapack validation was cancelled");
        }
    }

    private static MessageDigest digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException(failure);
        }
    }
}
