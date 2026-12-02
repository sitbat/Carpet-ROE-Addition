package dev.roe.carpet.addition.checkpoint;

import com.mojang.logging.LogUtils;
import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.storage.LevelResource;
import org.slf4j.Logger;

public final class CheckpointSaveBatch {
    private static final Logger LOGGER = LogUtils.getLogger();
    public static final String LEVEL_TAG = "roe_checkpoint_save_batch";
    static final String MARKER_TAG = "save_batch";
    private static final String RECEIPT_PREFIX = "roe-restart-checkpoint-consumed-";
    private static final Pattern RECEIPT_NAME = Pattern.compile(RECEIPT_PREFIX
            + "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\\.dat");

    private CheckpointSaveBatch() {}

    public interface LoadedLevelData {
        String roe$loadedCheckpointSaveBatch();
    }

    static UUID readMarkerBatch(CompoundTag marker) throws IOException {
        String text = marker.getStringOr(MARKER_TAG, "");
        try {
            UUID batch = UUID.fromString(text);
            if (text.equals(batch.toString())) {
                return batch;
            }
        } catch (IllegalArgumentException ignored) {
        }
        throw new IOException("Missing or invalid restart checkpoint save batch");
    }

    static void verifyLoaded(MinecraftServer server, Path marker, UUID expected) throws IOException {
        String loaded = server.getWorldData() instanceof LoadedLevelData data
                ? data.roe$loadedCheckpointSaveBatch() : null;
        if (expected == null) {
            if (loaded != null) {
                throw new IOException("An unbound restart checkpoint cannot restore a world with a checkpoint save batch");
            }
            return;
        }
        if (!expected.toString().equals(loaded)) {
            throw new IOException("Checkpoint save batch does not match the loaded world");
        }
        verifyOnDisk(server, expected);
        checkUnconsumed(receiptPath(marker, expected));
    }

    static void verifySaved(MinecraftServer server, UUID expected) throws IOException {
        Path path = server.getWorldPath(LevelResource.LEVEL_DATA_FILE);
        readMatchingData(path, expected);
        try (FileChannel channel = FileChannel.open(path, StandardOpenOption.WRITE)) {
            channel.force(true);
        }
    }

    static void verifyOnDisk(MinecraftServer server, UUID expected) throws IOException {
        readMatchingData(server.getWorldPath(LevelResource.LEVEL_DATA_FILE), expected);
    }

    static void consume(Path marker, UUID batch) throws IOException {
        Path receipt = receiptPath(marker, batch);
        checkUnconsumed(receipt);
        // The move commits consumption. A crash or error while compacting still leaves a receipt.
        Files.move(marker, receipt, StandardCopyOption.ATOMIC_MOVE);
        try (FileChannel channel = FileChannel.open(receipt, StandardOpenOption.WRITE,
                StandardOpenOption.TRUNCATE_EXISTING, LinkOption.NOFOLLOW_LINKS)) {
            channel.force(true);
        } catch (IOException | RuntimeException exception) {
            LOGGER.warn("Could not compact checkpoint consumption receipt {}", receipt.getFileName(), exception);
        }
        cleanOldReceipts(marker, receipt);
    }

    static void cleanOldReceipts(Path marker, Path keep) {
        try (var receipts = Files.newDirectoryStream(marker.getParent(),
                path -> RECEIPT_NAME.matcher(path.getFileName().toString()).matches())) {
            for (Path receipt : receipts) {
                if (!receipt.equals(keep) && Files.isRegularFile(receipt, LinkOption.NOFOLLOW_LINKS)) {
                    Files.deleteIfExists(receipt);
                }
            }
        } catch (IOException | RuntimeException exception) {
            LOGGER.warn("Could not clean old checkpoint consumption receipts", exception);
        }
    }

    private static Path receiptPath(Path marker, UUID batch) {
        return marker.resolveSibling(RECEIPT_PREFIX + batch + ".dat");
    }

    private static void checkUnconsumed(Path receipt) throws IOException {
        if (Files.exists(receipt, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Checkpoint save batch was already consumed");
        }
        if (!Files.notExists(receipt, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Could not check whether the checkpoint save batch was consumed");
        }
    }

    private static void readMatchingData(Path path, UUID expected) throws IOException {
        CompoundTag root;
        try (var bytes = Files.newInputStream(path);
             var gzip = new GZIPInputStream(bytes);
             var input = new DataInputStream(new BufferedInputStream(gzip))) {
            root = NbtIo.read(input, NbtAccounter.uncompressedQuota());
            if (input.read() != -1) {
                throw new IOException("Unexpected data after the world save");
            }
        } catch (IOException | RuntimeException exception) {
            throw new IOException("Could not read the world save batch from " + path.getFileName(), exception);
        }
        String onDisk = root.getCompound("Data").map(data -> data.getStringOr(LEVEL_TAG, "")).orElse("");
        if (!expected.toString().equals(onDisk)) {
            throw new IOException("Checkpoint save batch does not match " + path.getFileName());
        }
    }
}
