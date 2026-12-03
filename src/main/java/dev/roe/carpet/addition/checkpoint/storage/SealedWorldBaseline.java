package dev.roe.carpet.addition.checkpoint.storage;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.Writer;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.DosFileAttributeView;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;

/** A sealed, per-boot copy of the native world files that precede simulation. */
public final class SealedWorldBaseline implements AutoCloseable {
    private static final LinkOption NO_LINKS = LinkOption.NOFOLLOW_LINKS;
    private static final Path LEVEL = Path.of("level.dat");
    private static final Path LOCK = Path.of("session.lock");
    private static final Path ACTIVE_MARKER = Path.of("data", "roe-restart-checkpoint.dat");
    private static final Path PASSIVE_MARKER = Path.of("data", "roe-online-backup-checkpoint.dat");
    private static final Pattern CONSUMED = Pattern.compile(
            "roe-restart-checkpoint-consumed-[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}\\.dat");
    private static final int BUFFER_SIZE = 128 * 1024;

    public record Summary(int files, int directories, long bytes, String manifestSha256) {}

    private record Identity(Object fileKey, FileTime created) {
        static Identity of(BasicFileAttributes attributes) {
            return new Identity(attributes.fileKey(), attributes.creationTime());
        }
    }

    private record Stamp(boolean directory, long size, FileTime modified, Identity identity) {
        static Stamp of(BasicFileAttributes attributes) {
            Identity identity = Identity.of(attributes);
            return attributes.isDirectory() ? new Stamp(true, 0, null, identity)
                    : new Stamp(false, attributes.size(), attributes.lastModifiedTime(), identity);
        }
    }

    private record Entry(boolean directory, long size, String sha256) {}

    private final Path originalWorld;
    private final OwnedTree cache;
    private final Map<Path, Entry> manifest;
    private final Summary summary;
    private boolean closed;
    private int copies;

    private SealedWorldBaseline(Path originalWorld, OwnedTree cache, Map<Path, Entry> manifest) {
        this.originalWorld = originalWorld;
        this.cache = cache;
        this.manifest = Map.copyOf(manifest);
        this.summary = summarize(manifest);
    }

    public Set<Path> filePaths() {
        return manifest.entrySet().stream().filter(entry -> !entry.getValue().directory()).map(Map.Entry::getKey)
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
    }

    boolean containsPath(Path path) {
        return manifest.containsKey(path);
    }

    boolean hasDirectory(Predicate<Path> matches) {
        return manifest.entrySet().stream()
                .anyMatch(entry -> entry.getValue().directory() && matches.test(entry.getKey()));
    }

    void requireExactFile(Path relative, long size, String digest, String reason) throws IOException {
        var entry = manifest.get(relative);
        if (entry == null || entry.directory() || entry.size() != size || !entry.sha256().equals(digest)) {
            throw new IOException(reason + ": " + relative);
        }
    }

    void requireUtf8File(Path relative) throws IOException {
        Path file = cache.path.resolve(relative);
        requireRegular(file);
        try (var reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            reader.transferTo(Writer.nullWriter());
        }
    }

    void requireFileDigest(Path relative, String digest) throws IOException {
        var entry = manifest.get(relative);
        if (entry == null || entry.directory || !entry.sha256.equals(digest)) {
            throw new IOException("The sealed world file differs from its native startup publication: " + relative);
        }
    }

    void requireEmptyFabricAttachment(Path relative) throws IOException {
        var entry = manifest.get(relative);
        if (entry == null || entry.directory() || entry.size() > (1L << 20)) {
            throw new IOException("The sealed Fabric attachment file is unavailable: " + relative);
        }
        var root = NbtIo.readCompressed(cache.path.resolve(relative), NbtAccounter.create(1L << 20));
        if (!root.getCompound("data").orElseThrow(() -> new IOException("Invalid Fabric attachment file: " + relative))
                .isEmpty()) {
            throw new IOException("The sealed world contains persistent Fabric attachments: " + relative);
        }
    }

    /**
     * Called synchronously before worlds start, while the caller holds that world's native session lock.
     * Both arguments must exist. The cache directory must be private to its caller and outside the source world.
     */
    public static SealedWorldBaseline capture(Path world, Path privateRoot, BooleanSupplier eligible) throws IOException {
        Objects.requireNonNull(eligible);
        Path source = realDirectory(world);
        Path scratch = realDirectory(privateRoot);
        if (scratch.startsWith(source)) {
            throw new IOException("The baseline cache must be outside the source world");
        }
        requireRegular(source.resolve(LOCK));
        var before = inventory(source, true, eligible);
        Stamp level = before.get(LEVEL);
        if (level == null || level.directory) {
            throw new IOException("The source world has no existing level.dat");
        }
        var cache = new OwnedTree(Files.createTempDirectory(scratch, "roe-world-baseline-"));
        try {
            var manifest = new TreeMap<Path, Entry>();
            ByteBuffer buffer = ByteBuffer.allocate(BUFFER_SIZE);
            for (var item : before.entrySet()) {
                checkEligible(eligible);
                Path relative = item.getKey();
                Stamp stamp = item.getValue();
                Path target = cache.path.resolve(relative);
                if (stamp.directory) {
                    Files.createDirectory(target);
                    manifest.put(relative, new Entry(true, 0, ""));
                } else {
                    Path input = source.resolve(relative);
                    requireUnchanged(input, stamp);
                    String digest = copy(input, target, stamp.size, buffer, eligible);
                    requireUnchanged(input, stamp);
                    cache.makeReadOnly(target);
                    manifest.put(relative, new Entry(false, stamp.size, digest));
                }
            }
            requireSameInventory(before, inventory(source, true, eligible), "Source world changed during startup baseline capture");
            checkEligible(eligible);
            return new SealedWorldBaseline(source, cache, manifest);
        } catch (IOException | RuntimeException failure) {
            cleanup(cache, failure);
            throw failure;
        }
    }

    /** Copies the private immutable baseline on a worker. The destination must not already exist. */
    public Summary materialize(Path stage, BooleanSupplier eligible) throws IOException {
        Objects.requireNonNull(eligible);
        beginCopy();
        try {
            Path destination = stage.toAbsolutePath().normalize();
            Path parent = realDirectory(destination.getParent());
            destination = parent.resolve(destination.getFileName());
            if (overlaps(destination, originalWorld) || overlaps(destination, cache.path)) {
                throw new IOException("Stage overlaps the source world or its sealed cache");
            }
            cache.requireOwnership();
            var before = inventory(cache.path, false, eligible);
            requireManifest(before);
            checkEligible(eligible);
            var output = new OwnedTree(Files.createDirectory(destination));
            try {
                ByteBuffer buffer = ByteBuffer.allocate(BUFFER_SIZE);
                for (var member : before.entrySet()) {
                    checkEligible(eligible);
                    Path relative = member.getKey();
                    Path target = output.path.resolve(relative);
                    if (member.getValue().directory) {
                        Files.createDirectory(target);
                    } else {
                        Path input = cache.path.resolve(relative);
                        requireUnchanged(input, member.getValue());
                        Entry sealed = manifest.get(relative);
                        String actual = copy(input, target, sealed.size, buffer, eligible);
                        if (!sealed.sha256.equals(actual)) {
                            throw new IOException("Sealed baseline content differs: " + relative);
                        }
                        requireUnchanged(input, member.getValue());
                    }
                }
                requireSameInventory(before, inventory(cache.path, false, eligible), "Sealed baseline changed during materialization");
                requireManifest(inventory(output.path, false, eligible));
                checkEligible(eligible);
                return summary;
            } catch (IOException | RuntimeException failure) {
                cleanup(output, failure);
                throw failure;
            }
        } finally {
            endCopy();
        }
    }

    public Summary summary() {
        return summary;
    }

    private synchronized void beginCopy() throws IOException {
        if (closed) {
            throw new IOException("The startup baseline is closed");
        }
        copies++;
    }

    private synchronized void endCopy() {
        copies--;
    }

    /** Call after all materialization operations have stopped. */
    @Override
    public synchronized void close() throws IOException {
        if (copies != 0) {
            throw new IOException("The startup baseline still has an active reader");
        }
        if (!closed) {
            cache.remove();
            closed = true;
        }
    }

    private void requireManifest(Map<Path, Stamp> tree) throws IOException {
        if (!tree.keySet().equals(manifest.keySet())) {
            throw new IOException("Sealed baseline has added or missing paths");
        }
        for (var entry : manifest.entrySet()) {
            Stamp actual = tree.get(entry.getKey());
            Entry expected = entry.getValue();
            if (actual.directory != expected.directory || (!expected.directory && actual.size != expected.size)) {
                throw new IOException("Sealed baseline path type or size changed: " + entry.getKey());
            }
        }
    }

    private static void requireSameInventory(Map<Path, Stamp> before, Map<Path, Stamp> after, String message)
            throws IOException {
        if (!before.keySet().equals(after.keySet())) {
            throw new IOException(message + " (different paths)");
        }
        for (var member : before.entrySet()) {
            if (!member.getValue().equals(after.get(member.getKey()))) {
                throw new IOException(message + ": " + member.getKey());
            }
        }
    }

    private static Map<Path, Stamp> inventory(Path root, boolean skipWorldRuntime, BooleanSupplier eligible)
            throws IOException {
        var entries = new TreeMap<Path, Stamp>();
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attributes) throws IOException {
                checkEligible(eligible);
                requireRealPath(directory);
                if (!directory.equals(root)) {
                    Path relative = relative(root, directory);
                    if (skipWorldRuntime && excluded(relative)) {
                        throw new IOException("World runtime marker is a directory: " + relative);
                    }
                    entries.put(relative, Stamp.of(attributes));
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                checkEligible(eligible);
                Path relative = relative(root, file);
                if (!attributes.isRegularFile()) {
                    throw new IOException("Unexpected world file type or link: " + relative);
                }
                requireRealPath(file);
                if (!skipWorldRuntime || !excluded(relative)) {
                    entries.put(relative, Stamp.of(attributes));
                }
                return FileVisitResult.CONTINUE;
            }
        });
        return entries;
    }

    private static Path relative(Path root, Path member) throws IOException {
        Path relative = root.relativize(member);
        if (relative.toString().isEmpty() || relative.isAbsolute() || !relative.equals(relative.normalize())) {
            throw new IOException("Unsafe baseline relative path: " + relative);
        }
        for (Path part : relative) {
            String segment = part.toString();
            if (segment.indexOf('\\') >= 0 || segment.indexOf(':') >= 0) {
                throw new IOException("Unportable baseline relative path: " + relative);
            }
        }
        return relative;
    }

    private static boolean excluded(Path relative) {
        return relative.equals(LOCK) || relative.equals(ACTIVE_MARKER) || relative.equals(PASSIVE_MARKER)
                || (relative.getNameCount() == 2 && relative.getParent().equals(Path.of("data"))
                && CONSUMED.matcher(relative.getFileName().toString()).matches());
    }

    private static String copy(Path source, Path target, long size, ByteBuffer buffer, BooleanSupplier eligible)
            throws IOException {
        MessageDigest hash = sha256();
        long received = 0;
        try (var input = FileChannel.open(source, StandardOpenOption.READ, NO_LINKS);
             var output = FileChannel.open(target, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, NO_LINKS)) {
            while (true) {
                checkEligible(eligible);
                buffer.clear();
                int count = input.read(buffer);
                if (count < 0) {
                    break;
                }
                received += count;
                if (received > size) {
                    throw new IOException("Unexpected baseline file length: " + source);
                }
                buffer.flip();
                hash.update(buffer.asReadOnlyBuffer());
                while (buffer.hasRemaining()) {
                    checkEligible(eligible);
                    output.write(buffer);
                }
            }
            if (received != size) {
                throw new IOException("Unexpected baseline file length: " + source);
            }
            output.force(true);
        }
        return HexFormat.of().formatHex(hash.digest());
    }

    private static Summary summarize(Map<Path, Entry> manifest) {
        MessageDigest digest = sha256();
        int files = 0;
        long bytes = 0;
        for (var value : manifest.entrySet()) {
            Entry entry = value.getValue();
            String path = value.getKey().toString().replace(value.getKey().getFileSystem().getSeparator(), "/");
            byte[] name = path.getBytes(StandardCharsets.UTF_8);
            digest.update(ByteBuffer.allocate(4).putInt(name.length).flip());
            digest.update(name);
            digest.update((byte) (entry.directory ? 1 : 0));
            digest.update(entry.sha256.getBytes(StandardCharsets.US_ASCII));
            if (!entry.directory) {
                files++;
                bytes += entry.size;
            }
        }
        return new Summary(files, manifest.size() - files, bytes, HexFormat.of().formatHex(digest.digest()));
    }

    private static boolean overlaps(Path left, Path right) {
        return left.startsWith(right) || right.startsWith(left);
    }

    private static Path realDirectory(Path input) throws IOException {
        if (input == null) {
            throw new IOException("Expected a real directory");
        }
        Path path = input.toAbsolutePath().normalize();
        if (!Files.isDirectory(path, NO_LINKS)) {
            throw new IOException("Expected a real directory: " + path);
        }
        requireRealPath(path);
        return path;
    }

    private static void requireRealPath(Path path) throws IOException {
        Path resolved;
        try {
            resolved = path.toRealPath();
        } catch (IOException unresolved) {
            throw new IOException("Cannot establish the real path: " + path, unresolved);
        }
        if (!path.equals(resolved)) {
            throw new IOException("Unexpected directory or file link: " + path);
        }
    }

    private static void requireRegular(Path path) throws IOException {
        if (!Files.isRegularFile(path, NO_LINKS)) {
            throw new IOException("Expected a regular file: " + path);
        }
        requireRealPath(path);
    }

    private static void requireUnchanged(Path file, Stamp stamp) throws IOException {
        requireRegular(file);
        Stamp current = Stamp.of(Files.readAttributes(file, BasicFileAttributes.class, NO_LINKS));
        if (!current.equals(stamp)) {
            throw new IOException("Baseline file changed during copying: " + file);
        }
    }

    private static void checkEligible(BooleanSupplier eligible) throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted() || !eligible.getAsBoolean()) {
            throw new InterruptedIOException("World baseline operation was cancelled");
        }
    }

    static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static void cleanup(OwnedTree tree, Throwable failure) {
        try {
            tree.remove();
        } catch (IOException cleanup) {
            failure.addSuppressed(cleanup);
        }
    }

    private static final class OwnedTree {
        private final Path path;
        private final Identity identity;
        private final Map<Path, Identity> protectedFiles = new HashMap<>();

        private OwnedTree(Path path) throws IOException {
            this.path = realDirectory(path);
            this.identity = Identity.of(Files.readAttributes(path, BasicFileAttributes.class, NO_LINKS));
        }

        private void makeReadOnly(Path file) throws IOException {
            requireRegular(file);
            var key = Identity.of(Files.readAttributes(file, BasicFileAttributes.class, NO_LINKS));
            protectedFiles.put(file, key);
            setWritable(file, false);
        }

        private void requireOwnership() throws IOException {
            realDirectory(path);
            if (!identity.equals(Identity.of(Files.readAttributes(path, BasicFileAttributes.class, NO_LINKS)))) {
                throw new IOException("Private baseline directory was replaced: " + path);
            }
        }

        private void remove() throws IOException {
            requireOwnership();
            Files.walkFileTree(path, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attributes) throws IOException {
                    requireRealPath(directory);
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                    Identity protectedKey = protectedFiles.get(file);
                    if (protectedKey != null && attributes.isRegularFile() && protectedKey.equals(Identity.of(attributes))) {
                        requireRealPath(file);
                        setWritable(file, true);
                    }
                    Files.delete(file);
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult postVisitDirectory(Path directory, IOException failure) throws IOException {
                    if (failure != null) {
                        throw failure;
                    }
                    requireRealPath(directory);
                    Files.delete(directory);
                    return FileVisitResult.CONTINUE;
                }
            });
        }

        private static void setWritable(Path file, boolean writable) throws IOException {
            var posix = Files.getFileAttributeView(file, PosixFileAttributeView.class, NO_LINKS);
            if (posix != null) {
                var permissions = EnumSet.noneOf(PosixFilePermission.class);
                permissions.addAll(posix.readAttributes().permissions());
                if (writable) {
                    permissions.add(PosixFilePermission.OWNER_WRITE);
                } else {
                    permissions.removeAll(EnumSet.of(PosixFilePermission.OWNER_WRITE,
                            PosixFilePermission.GROUP_WRITE, PosixFilePermission.OTHERS_WRITE));
                }
                posix.setPermissions(permissions);
            } else {
                var dos = Files.getFileAttributeView(file, DosFileAttributeView.class, NO_LINKS);
                if (dos != null) {
                    dos.setReadOnly(!writable);
                }
            }
        }
    }
}
