package dev.roe.carpet.addition.checkpoint.storage;

import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.storage.RegionFileStorage;
import net.minecraft.world.level.chunk.storage.RegionStorageInfo;
import net.minecraft.world.level.dimension.DimensionType;

/** Writes detached versions to a caller-owned private stage. The caller discards it on any failure. */
public final class OwnedMcaBarrier {
    public enum Lane {
        TERRAIN("region", "chunk"), ENTITIES("entities", "entities"), POI("poi", "poi");

        private final String folder;
        private final String storageType;

        Lane(String folder, String storageType) {
            this.folder = folder;
            this.storageType = storageType;
        }
    }

    public record Slot(ResourceKey<Level> dimension, Lane lane, ChunkPos pos) {
        public Slot {
            Objects.requireNonNull(dimension);
            Objects.requireNonNull(lane);
            Objects.requireNonNull(pos);
        }
    }

    public record Pending(Slot slot, CompletableFuture<Version> ready) {
        public Pending {
            Objects.requireNonNull(slot);
            Objects.requireNonNull(ready);
        }
    }

    /** A null payload is a selected deletion. Absent evidence has no Version. */
    public record Version(long cutTick, CompoundTag payload) {
        public Version {
            payload = payload == null ? null : payload.copy();
        }

        @Override
        public CompoundTag payload() {
            return payload == null ? null : payload.copy();
        }
    }

    public record Receipt(long cutTick, int records, int deletions, int forcedFiles) {}

    private record Group(ResourceKey<Level> dimension, Lane lane) {}
    private record Resolved(ChunkPos pos, Version version) {}

    private OwnedMcaBarrier() {}

    /**
     * Call on a background worker. The path must already be a privately owned directory.
     * The caller guarantees exclusive access and has copied existing files without hard links.
     * The caller remains responsible for baseline coverage and publishing the complete world.
     */
    public static Receipt writeAndVerify(Path stageWorld, long expectedTick, List<Pending> pending,
                                         long deadlineNanos) throws Exception {
        Path root = stageWorld.toAbsolutePath().normalize();
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS) || !root.toRealPath().equals(root)) {
            throw new IOException("The stage must be an existing, real directory");
        }
        var slots = new HashSet<Slot>();
        var groups = new LinkedHashMap<Group, List<Resolved>>();
        for (Pending item : List.copyOf(pending)) {
            if (!slots.add(item.slot)) {
                throw new IOException("Duplicate region slot " + item.slot);
            }
            Version version = item.ready.get(timeLeft(deadlineNanos), TimeUnit.NANOSECONDS);
            if (version == null || version.cutTick != expectedTick) {
                throw new IOException("No version for requested tick " + expectedTick + " at " + item.slot);
            }
            Group group = new Group(item.slot.dimension, item.slot.lane);
            groups.computeIfAbsent(group, ignored -> new ArrayList<>()).add(new Resolved(item.slot.pos, version));
        }

        int deletions = 0;
        int forced = 0;
        for (var entry : groups.entrySet()) {
            Group group = entry.getKey();
            Lane lane = group.lane;
            Path dir = DimensionType.getStorageFolder(group.dimension, root).resolve(lane.folder).normalize();
            createOwnedDirectories(root, dir);
            var info = new RegionStorageInfo("checkpoint-stage", group.dimension, lane.storageType);
            List<Resolved> records = entry.getValue();
            records.sort(Comparator.comparingInt((Resolved r) -> r.pos.getRegionX())
                    .thenComparingInt(r -> r.pos.getRegionZ()));

            try (var writer = new RegionFileStorage(info, dir, false)) {
                for (Resolved record : records) {
                    timeLeft(deadlineNanos);
                    ChunkPos pos = record.pos;
                    Path region = region(dir, pos);
                    Path external = external(dir, pos);
                    rejectLink(region);
                    rejectLink(external);
                    if (record.version.payload != null || attributes(region) != null) {
                        // The isolated stage uses native blocking I/O. Live C2ME keeps its own async worker.
                        writer.write(pos, record.version.payload);
                    }
                }
            }

            var files = new LinkedHashSet<Path>();
            try (var reader = new RegionFileStorage(info, dir, false)) {
                for (Resolved record : records) {
                    timeLeft(deadlineNanos);
                    ChunkPos pos = record.pos;
                    Path region = region(dir, pos);
                    Path external = external(dir, pos);
                    if (!Objects.equals(record.version.payload, reader.read(pos))) {
                        throw new IOException("MCA readback disagrees for " + group + " at " + pos);
                    }
                    if (record.version.payload == null) {
                        // A corrupt existing entry might also produce a null native read.
                        requireClearedSlot(region, pos);
                        if (attributes(external) != null) {
                            throw new IOException("Deleted slot still has a sidecar " + external);
                        }
                        deletions++;
                    }
                    if (attributes(region) != null) {
                        files.add(region);
                    }
                    if (attributes(external) != null) {
                        files.add(external);
                    }
                }
            }
            for (Path file : files) {
                timeLeft(deadlineNanos);
                try (var channel = FileChannel.open(file, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                    channel.force(true);
                }
            }
            forced += files.size();
        }
        timeLeft(deadlineNanos);
        return new Receipt(expectedTick, slots.size(), deletions, forced);
    }

    private static long timeLeft(long deadlineNanos) throws TimeoutException {
        long remaining = deadlineNanos - System.nanoTime();
        if (remaining <= 0) {
            throw new TimeoutException("Stage write budget expired");
        }
        return remaining;
    }

    private static void createOwnedDirectories(Path root, Path directory) throws IOException {
        if (!directory.startsWith(root)) {
            throw new IOException("Dimension storage escapes stage: " + directory);
        }
        Path current = root;
        for (Path segment : root.relativize(directory)) {
            current = current.resolve(segment);
            BasicFileAttributes attributes = attributes(current);
            if (attributes == null) {
                Files.createDirectory(current);
            } else if (!attributes.isDirectory() || !current.toRealPath().equals(current)) {
                throw new IOException("Unsafe stage path: " + current);
            }
        }
    }

    private static void rejectLink(Path path) throws IOException {
        BasicFileAttributes attributes = attributes(path);
        if (attributes != null && (attributes.isSymbolicLink() || !path.toRealPath().equals(path))) {
            throw new IOException("Unsafe stage file: " + path);
        }
    }

    private static BasicFileAttributes attributes(Path path) throws IOException {
        try {
            return Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        } catch (NoSuchFileException absent) {
            return null;
        }
    }

    private static void requireClearedSlot(Path region, ChunkPos pos) throws IOException {
        if (attributes(region) == null) {
            return;
        }
        try (var file = FileChannel.open(region, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            int index = pos.getRegionLocalX() + 32 * pos.getRegionLocalZ();
            long offset = 4L * index;
            var entry = ByteBuffer.allocate(Integer.BYTES);
            while (entry.hasRemaining()) {
                if (file.read(entry, offset + entry.position()) <= 0) {
                    throw new EOFException("Incomplete MCA header in " + region);
                }
            }
            if (entry.flip().getInt() != 0) {
                throw new IOException("Deleted slot still has a sector in " + region + " at " + pos);
            }
        }
    }

    private static Path region(Path dir, ChunkPos pos) {
        return dir.resolve("r." + pos.getRegionX() + "." + pos.getRegionZ() + ".mca");
    }

    private static Path external(Path dir, ChunkPos pos) {
        return dir.resolve("c." + pos.x() + "." + pos.z() + ".mcc");
    }
}
