package dev.roe.carpet.addition.checkpoint.storage;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;

/** Emits the sealed whole-world receipt understood by Prime Backup's V2 bridge. */
public final class NativeBackupManifest {
    public static final String FILENAME = "roe-capture-manifest.json";
    public static final Path SIDECAR = Path.of("data", "roe-online-backup-checkpoint.dat");
    private static final Path MARKER = Path.of("data", "roe-restart-checkpoint.dat");
    private static final Pattern ID = Pattern.compile("[0-9a-f]{32}");
    private static final Pattern CONSUMED = Pattern.compile("roe-restart-checkpoint-consumed-[0-9a-f-]{36}\\.dat");
    private static final int MAX_ENTRIES = 100_000;
    private static final long MAX_MANIFEST = 64L << 20;

    private NativeBackupManifest() {}

    public static JsonObject seal(Path directory, String worldName, String requestId, long gameTime,
                                  UUID batch, long captureNanos, BooleanSupplier eligible) throws IOException {
        if (!ID.matcher(requestId).matches() || gameTime < 0 || captureNanos < 0
                || !safeComponent(worldName)) {
            throw new IOException("Invalid backup receipt identity");
        }
        Path root = directory.toAbsolutePath().normalize();
        Path world = root.resolve(worldName);
        var rootAttributes = physical(root);
        var worldAttributes = physical(world);
        if (!rootAttributes.isDirectory() || !worldAttributes.isDirectory()) {
            throw new IOException("The native archive stage must be a private directory");
        }
        try (var rootEntries = Files.newDirectoryStream(root)) {
            var iterator = rootEntries.iterator();
            if (!iterator.hasNext() || !iterator.next().equals(world) || iterator.hasNext()) {
                throw new IOException("Unexpected entries beside the captured world");
            }
        }

        requireEligible(eligible);
        verifyCheckpoint(world, gameTime, batch);
        var seal = identity(worldName, requestId, gameTime, batch);
        seal.addProperty("version", 1);
        var entries = new JsonArray();
        seal.add("files", entries);
        byte[] buffer = new byte[128 * 1024];
        long total = 0;
        try (var paths = Files.walk(world)) {
            for (var iterator = paths.sorted().iterator(); iterator.hasNext(); ) {
                requireEligible(eligible);
                Path path = iterator.next();
                var attributes = physical(path);
                if (attributes.isDirectory()) {
                    continue;
                }
                Path relative = world.relativize(path);
                String filename = path.getFileName().toString();
                if (!attributes.isRegularFile() || filename.equals("session.lock") || relative.equals(MARKER)
                        || Path.of("data").equals(relative.getParent()) && CONSUMED.matcher(filename).matches()
                        || entries.size() >= MAX_ENTRIES) {
                    throw new IOException("Unsafe or excessive files in the native checkpoint");
                }
                for (Path component : relative) {
                    if (!safeComponent(component.toString())) {
                        throw new IOException("An archived file has an unsupported filename");
                    }
                }
                total = Math.addExact(total, attributes.size());
                var entry = new JsonObject();
                entry.addProperty("path", worldName + "/" + relative.toString().replace('\\', '/'));
                entry.addProperty("size", attributes.size());
                entry.addProperty("sha256", digest(path, buffer, eligible));
                entries.add(entry);
            }
        }

        byte[] manifest = seal.toString().getBytes(StandardCharsets.UTF_8);
        if (manifest.length > MAX_MANIFEST) {
            throw new IOException("The sealed checkpoint inventory exceeds Prime Backup's read limit");
        }
        requireEligible(eligible);
        try (var file = FileChannel.open(root.resolve(FILENAME), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            var bytes = ByteBuffer.wrap(manifest);
            while (bytes.hasRemaining()) {
                file.write(bytes);
            }
            file.force(true);
        }

        var reply = identity(worldName, requestId, gameTime, batch);
        reply.addProperty("status", "ready");
        reply.addProperty("reason", "");
        reply.addProperty("capture_ns", captureNanos);
        reply.addProperty("bytes", total);
        reply.addProperty("manifest_sha256", HexFormat.of().formatHex(sha256().digest(manifest)));
        if (batch != null) {
            reply.addProperty("batch", batch.toString());
        }
        return reply;
    }

    private static JsonObject identity(String world, String id, long tick, UUID batch) {
        var value = new JsonObject();
        value.addProperty("id", id);
        value.addProperty("world_name", world);
        value.addProperty("mode", batch == null ? "normal" : "checkpoint");
        value.addProperty("tick", tick);
        return value;
    }

    private static void verifyCheckpoint(Path world, long tick, UUID batch) throws IOException {
        Path levelFile = world.resolve("level.dat");
        if (!physical(levelFile).isRegularFile()) {
            throw new IOException("The stage lacks a writable world save");
        }
        var data = NbtIo.readCompressed(levelFile, NbtAccounter.create(64L << 20)).getCompoundOrEmpty("Data");
        Path sidecar = world.resolve(SIDECAR);
        if (data.getLongOr("Time", -1) != tick || !Files.notExists(world.resolve(MARKER), LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("The staged level does not identify the requested cut");
        }
        if (batch == null) {
            if (data.contains("roe_checkpoint_save_batch") || !Files.notExists(sidecar, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("An ordinary backup contains checkpoint state");
            }
        } else if (!batch.toString().equals(data.getStringOr("roe_checkpoint_save_batch", ""))
                || !physical(sidecar).isRegularFile()
                || !batch.toString().equals(NbtIo.readCompressed(sidecar, NbtAccounter.create(64L << 20))
                        .getStringOr("save_batch", ""))) {
            throw new IOException("The staged level and checkpoint were not captured together");
        }
    }

    private static BasicFileAttributes physical(Path path) throws IOException {
        var attributes = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (attributes.isOther() || attributes.isSymbolicLink() || !path.toRealPath().equals(path)) {
            throw new IOException("The native archive contains a redirected path");
        }
        return attributes;
    }

    private static boolean safeComponent(String name) {
        return !name.isEmpty() && !name.equals(".") && !name.equals("..")
                && name.indexOf('/') == -1 && name.indexOf('\\') == -1 && name.indexOf(':') == -1
                && name.indexOf('\0') == -1 && !name.endsWith(".") && !name.endsWith(" ");
    }

    private static String digest(Path file, byte[] buffer, BooleanSupplier eligible) throws IOException {
        var hasher = sha256();
        try (var input = Files.newInputStream(file)) {
            for (int count; (count = input.read(buffer)) != -1;) {
                requireEligible(eligible);
                hasher.update(buffer, 0, count);
            }
        }
        return HexFormat.of().formatHex(hasher.digest());
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    private static void requireEligible(BooleanSupplier eligible) throws IOException {
        if (!eligible.getAsBoolean()) {
            throw new InterruptedIOException("The native checkpoint manifest was cancelled");
        }
    }
}
