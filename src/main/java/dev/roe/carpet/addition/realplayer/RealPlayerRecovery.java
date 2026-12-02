package dev.roe.carpet.addition.realplayer;

import com.mojang.logging.LogUtils;
import dev.roe.carpet.addition.checkpoint.CheckpointRestart;
import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.UUID;
import java.util.zip.GZIPInputStream;
import net.minecraft.SharedConstants;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.UUIDUtil;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.storage.LevelResource;
import org.slf4j.Logger;

final class RealPlayerRecovery {
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final int FORMAT = 1;

    private RealPlayerRecovery() {}

    static Path playerFile(MinecraftServer server, UUID owner) {
        return server.getWorldPath(LevelResource.PLAYER_DATA_DIR).resolve(owner + ".dat");
    }

    static Path pendingFile(MinecraftServer server, UUID owner) {
        return server.getWorldPath(LevelResource.ROOT).resolve("data").resolve("roe-realplayer-pending")
                .resolve(owner + ".dat");
    }

    static boolean hasPending(MinecraftServer server, UUID owner) {
        return !Files.notExists(pendingFile(server, owner), LinkOption.NOFOLLOW_LINKS);
    }

    static int inspect(CommandSourceStack source, UUID owner) {
        try {
            Entry entry = readPending(source.getServer(), owner);
            if (entry == null) {
                source.sendFailure(Component.literal("No pending inventory for " + owner));
                return 0;
            }
            source.sendSuccess(() -> Component.literal("Pending inventory for " + owner + " (revision "
                    + entry.revision() + ") at " + pendingFile(source.getServer(), owner)), false);
            return 1;
        } catch (IOException | RuntimeException exception) {
            return reportFailure(source, owner, exception);
        }
    }

    static int resolve(CommandSourceStack source, UUID owner, UUID revision, boolean apply) {
        MinecraftServer server = source.getServer();
        if (CheckpointRestart.isRecovering(server)) {
            source.sendFailure(Component.literal("Wait until checkpoint recovery has finished."));
            return 0;
        }
        if (server.getPlayerList().getPlayer(owner) != null) {
            source.sendFailure(Component.literal("The player and inventory session must both be offline."));
            return 0;
        }
        try {
            Entry entry = readPending(server, owner);
            if (entry == null || !entry.revision().equals(revision)) {
                source.sendFailure(Component.literal("That pending inventory revision is unavailable. Inspect it again."));
                return 0;
            }
            verifyUnresolved(server, owner, entry);
            if (apply) {
                Path file = playerFile(server, owner);
                CompoundTag expected = readExact(file);
                CompoundTag applicableData = currentPlayerData(server, owner, expected);
                CompoundTag current = RealPlayerSessions.itemTags(applicableData);
                if (!current.equals(entry.proposed())) {
                    if (!current.equals(entry.base())) {
                        source.sendFailure(Component.literal("The saved inventory differs from both the base and proposal. "
                                + "Reconcile the files manually before archiving this revision."));
                        return 0;
                    }
                    CompoundTag updated = applicableData.copy();
                    RealPlayerSessions.copyItems(entry.proposed(), updated);
                    beginApply(server, owner, entry);
                    writePlayer(file, owner, expected, updated);
                }
            }
            archive(server, owner, entry, apply ? "applied" : "acknowledged");
            source.sendSuccess(() -> Component.literal("Archived pending inventory for " + owner + " (revision "
                    + revision + ")"), false);
            return 1;
        } catch (IOException | RuntimeException exception) {
            return reportFailure(source, owner, exception);
        }
    }

    private static int reportFailure(CommandSourceStack source, UUID owner, Exception exception) {
        LOGGER.error("Could not process pending inventory for {}", owner, exception);
        source.sendFailure(Component.literal("Could not process pending inventory. Check the server log."));
        return 0;
    }

    private static CompoundTag currentPlayerData(MinecraftServer server, UUID owner, CompoundTag expected) throws IOException {
        if (expected.read("UUID", UUIDUtil.CODEC).filter(owner::equals).isEmpty()) {
            throw new IOException("The player UUID differs from the pending inventory");
        }
        int version = NbtUtils.getDataVersion(expected);
        int currentVersion = SharedConstants.getCurrentVersion().dataVersion().version();
        if (version == currentVersion) {
            return expected;
        }
        if (version <= 0 || version > currentVersion) {
            throw new IOException("Unsupported player data version " + version + "; reconcile this file manually");
        }
        CompoundTag upgraded = RealPlayerSessions.upgradePlayerData(server, expected.copy());
        if (!withoutItemsAndVersion(expected).equals(withoutItemsAndVersion(upgraded))) {
            throw new IOException("Upgrading player data would also change non-inventory fields; reconcile this file manually");
        }
        return NbtUtils.addCurrentDataVersion(upgraded);
    }

    private static CompoundTag withoutItemsAndVersion(CompoundTag data) {
        CompoundTag result = data.copy();
        RealPlayerSessions.copyItems(new CompoundTag(), result);
        result.remove("DataVersion");
        return result;
    }

    static Entry readPending(MinecraftServer server, UUID owner) throws IOException {
        Path file = pendingFile(server, owner);
        if (Files.notExists(file, LinkOption.NOFOLLOW_LINKS)) {
            return null;
        }
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Expected a pending inventory file at " + file);
        }
        CompoundTag tag = readExact(file);
        if (tag.getIntOr("format", -1) != FORMAT || !owner.equals(readUuid(tag, "owner"))) {
            throw new IOException("Invalid pending inventory format or owner in " + file);
        }
        UUID session = readUuid(tag, "session");
        UUID revision = readUuid(tag, "revision");
        CompoundTag base = tag.getCompound("base_items").orElseThrow(() -> new IOException("Missing base inventory in " + file));
        CompoundTag proposed = tag.getCompound("proposed_items")
                .orElseThrow(() -> new IOException("Missing proposed inventory in " + file));
        if (NbtUtils.getDataVersion(tag) != SharedConstants.getCurrentVersion().dataVersion().version()) {
            throw new IOException("Unsupported pending inventory data version in " + file);
        }
        RealPlayerInventoryValidation.validate(server, base, proposed);
        return new Entry(session, revision, base, proposed, tag);
    }

    static Entry preserve(MinecraftServer server, UUID owner, UUID session, Entry existing,
                          CompoundTag base, CompoundTag proposed) throws IOException {
        if (existing != null && existing.proposed().equals(proposed)) {
            return existing;
        }
        RealPlayerInventoryValidation.validate(server, base, proposed);
        Path file = pendingFile(server, owner);
        Files.createDirectories(file.getParent());
        UUID revision = UUID.randomUUID();
        CompoundTag tag = new CompoundTag();
        tag.putInt("format", FORMAT);
        tag.putString("owner", owner.toString());
        tag.putString("session", session.toString());
        tag.putString("revision", revision.toString());
        tag.put("base_items", base.copy());
        tag.put("proposed_items", proposed.copy());
        NbtUtils.addCurrentDataVersion(tag);
        writeVerified(file, existing == null ? null : existing.tag(), tag);
        Entry saved = readPending(server, owner);
        if (saved == null || !saved.tag().equals(tag)) {
            throw new IOException("The published pending inventory could not be verified at " + file);
        }
        LOGGER.warn("Preserved pending inventory for {} at {} (revision {})", owner, file, revision);
        return saved;
    }

    static void archive(MinecraftServer server, UUID owner, Entry entry, String resolution) throws IOException {
        Path file = pendingFile(server, owner);
        Path archive = archiveFile(file, owner, entry.revision(), resolution);
        Files.createDirectories(archive.getParent());
        verifyUnresolved(server, owner, entry);
        if (!entry.tag().equals(readExact(file))) {
            throw new IOException("Pending inventory changed for " + owner);
        }
        Files.move(file, archive, StandardCopyOption.ATOMIC_MOVE);
        try {
            Files.deleteIfExists(archiveFile(file, owner, entry.revision(), "applying"));
        } catch (IOException exception) {
            LOGGER.warn("Could not clean the write reservation for archived inventory revision {}", entry.revision(), exception);
        }
        LOGGER.info("Archived pending inventory for {} at {}", owner, archive);
    }

    static void verifyUnresolved(MinecraftServer server, UUID owner, Entry entry) throws IOException {
        Path file = pendingFile(server, owner);
        Path directory = archiveDirectory(file);
        try {
            if (!Files.readAttributes(directory, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).isDirectory()) {
                throw new IOException("The inventory archive path is not a directory: " + directory);
            }
        } catch (NoSuchFileException missing) {
            return;
        }
        try (var contents = Files.newDirectoryStream(directory)) {
            // Check directory traversal before relying on individual receipt lookups.
            contents.iterator().hasNext();
        }
        for (String resolution : new String[]{"applied", "acknowledged"}) {
            Path receipt = archiveFile(file, owner, entry.revision(), resolution);
            try {
                Files.readAttributes(receipt, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                throw new IOException("Pending inventory revision " + entry.revision() + " was already resolved for " + owner);
            } catch (NoSuchFileException missing) {
                // The receipt was definitely absent. An inaccessible receipt is a failure.
            }
        }
    }

    static void beginApply(MinecraftServer server, UUID owner, Entry entry) throws IOException {
        Path file = pendingFile(server, owner);
        Files.createDirectories(archiveDirectory(file));
        verifyUnresolved(server, owner, entry);
        Path reservation = archiveFile(file, owner, entry.revision(), "applying");
        try (FileChannel channel = FileChannel.open(reservation, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            // If the archive move later fails, this revision must never write inventory again.
            channel.force(true);
        } catch (FileAlreadyExistsException interrupted) {
            throw new IOException("Pending inventory revision " + entry.revision()
                    + " may already have been applied. Reconcile the files manually before archiving this revision.", interrupted);
        }
    }

    private static Path archiveDirectory(Path file) {
        return file.getParent().resolve("archive");
    }

    private static Path archiveFile(Path file, UUID owner, UUID revision, String resolution) {
        return archiveDirectory(file).resolve(owner + "-" + revision + "-" + resolution + ".dat");
    }

    static void writePlayer(Path file, UUID owner, CompoundTag expected, CompoundTag updated) throws IOException {
        if (updated.read("UUID", UUIDUtil.CODEC).filter(owner::equals).isEmpty()) {
            throw new IOException("Player data does not match " + owner);
        }
        writeVerified(file, expected, updated);
    }

    private static void writeVerified(Path file, CompoundTag expected, CompoundTag updated) throws IOException {
        Path temporary = Files.createTempFile(file.getParent(), "player-inventory-", ".tmp");
        try {
            NbtIo.writeCompressed(updated, temporary);
            try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.WRITE)) {
                channel.force(true);
            }
            if (!updated.equals(readExact(temporary))) {
                throw new IOException("Could not verify the new inventory data for " + file);
            }
            if (expected == null ? !Files.notExists(file, LinkOption.NOFOLLOW_LINKS) : !expected.equals(readExact(file))) {
                throw new IOException("Inventory data changed while writing " + file);
            }
            Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private static CompoundTag readExact(Path file) throws IOException {
        try (var bytes = Files.newInputStream(file);
             var gzip = new GZIPInputStream(bytes);
             var input = new DataInputStream(new BufferedInputStream(gzip))) {
            CompoundTag result = NbtIo.read(input, NbtAccounter.unlimitedHeap());
            if (input.read() != -1) {
                throw new IOException("Unexpected data after the inventory NBT in " + file);
            }
            return result;
        }
    }

    private static UUID readUuid(CompoundTag tag, String field) throws IOException {
        try {
            return UUID.fromString(tag.getStringOr(field, ""));
        } catch (IllegalArgumentException exception) {
            throw new IOException("Invalid pending inventory field " + field, exception);
        }
    }

    record Entry(UUID session, UUID revision, CompoundTag base, CompoundTag proposed, CompoundTag tag) {}
}
