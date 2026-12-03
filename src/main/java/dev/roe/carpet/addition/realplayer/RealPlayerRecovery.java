package dev.roe.carpet.addition.realplayer;

import com.mojang.logging.LogUtils;
import dev.roe.carpet.addition.checkpoint.CheckpointRestart;
import dev.roe.carpet.addition.checkpoint.storage.FixedCheckpointAux;
import dev.roe.carpet.addition.command.RoeCommandFeedback;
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
import net.minecraft.ChatFormatting;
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
        return pendingDirectory(server).resolve(owner + ".dat");
    }

    static Path pendingDirectory(MinecraftServer server) {
        return server.getWorldPath(LevelResource.ROOT).resolve("data").resolve("roe-realplayer-pending");
    }

    static boolean hasPending(MinecraftServer server, UUID owner) {
        return !Files.notExists(pendingFile(server, owner), LinkOption.NOFOLLOW_LINKS);
    }

    static int inspect(CommandSourceStack source, UUID owner) {
        try {
            Entry entry = readPending(source.getServer(), owner);
            if (entry == null) {
                RealPlayerCommand.failure(source, "No pending inventory for " + owner,
                        "该玩家没有待合并物品。\n玩家 UUID " + owner);
                return 0;
            }
            Path file = pendingFile(source.getServer(), owner);
            RoeCommandFeedback.success(source, "Pending inventory for " + owner + " (revision "
                            + entry.revision() + ") at " + file,
                    Component.literal("找到待合并物品").append(details(owner, entry.revision(), file)), false);
            return 1;
        } catch (IOException | RuntimeException exception) {
            return reportFailure(source, owner, null, exception);
        }
    }

    static int resolve(CommandSourceStack source, UUID owner, UUID revision, boolean apply) {
        MinecraftServer server = source.getServer();
        if (CheckpointRestart.isRecovering(server)) {
            RealPlayerCommand.failure(source, "Wait until checkpoint recovery has finished.",
                    "检查点正在恢复，请等恢复完成后再处理待合并物品。");
            return 0;
        }
        if (server.getPlayerList().getPlayer(owner) != null) {
            RealPlayerCommand.failure(source, "The player and inventory session must both be offline.",
                    "请先让该玩家下线并关闭物品栏会话，再处理待合并物品。\n玩家 UUID " + owner);
            return 0;
        }
        try {
            Entry entry = readPending(server, owner);
            if (entry == null || !entry.revision().equals(revision)) {
                RealPlayerCommand.failure(source, "That pending inventory revision is unavailable. Inspect it again.",
                        "该修订已处理或当前不可用。请重新运行 /realplayerRecovery " + owner + " inspect。");
                return 0;
            }
            verifyUnresolved(server, owner, entry);
            boolean alreadyApplied = false;
            if (apply) {
                Path file = playerFile(server, owner);
                CompoundTag expected = readExact(file);
                CompoundTag applicableData = currentPlayerData(server, owner, expected);
                CompoundTag current = RealPlayerSessions.itemTags(applicableData);
                alreadyApplied = current.equals(entry.proposed());
                if (!alreadyApplied) {
                    if (!current.equals(entry.base())) {
                        RealPlayerCommand.failure(source, "The saved inventory differs from both the base and proposal. "
                                        + "Reconcile the files manually before archiving this revision.",
                                "原存档的物品与记录中的两个版本都不一致，已拒绝应用。请人工核对存档和记录后再归档。\n"
                                        + file + "\n" + pendingFile(server, owner));
                        return 0;
                    }
                    CompoundTag updated = applicableData.copy();
                    RealPlayerSessions.copyItems(entry.proposed(), updated);
                    beginApply(server, owner, entry);
                    writePlayer(file, owner, expected, updated);
                }
            }
            String resolution = apply ? "applied" : "acknowledged";
            archive(server, owner, entry, resolution);
            String result = !apply ? "已归档待合并物品" : alreadyApplied
                    ? "玩家存档已包含待合并物品，记录已归档" : "已应用待合并物品并归档";
            Path file = archiveFile(pendingFile(server, owner), owner, revision, resolution);
            RoeCommandFeedback.success(source, "Archived pending inventory for " + owner + " (revision " + revision + ")",
                    Component.literal(result).withStyle(ChatFormatting.GREEN).append(details(owner, revision, file)), false);
            return 1;
        } catch (IOException | RuntimeException exception) {
            return reportFailure(source, owner, revision, exception);
        }
    }

    private static Component details(UUID owner, UUID revision, Path file) {
        return Component.literal("\n玩家 UUID " + owner + " · 修订号 " + revision + "\n" + file)
                .withStyle(ChatFormatting.GRAY);
    }

    private static int reportFailure(CommandSourceStack source, UUID owner, UUID revision, Exception exception) {
        LOGGER.error("Could not process pending inventory for {}", owner, exception);
        String message = exception instanceof UnsafeRecoveryException refusal ? refusal.playerMessage
                : "待合并物品处理失败，请查看服务端日志。";
        String record = revision == null ? "" : "\n修订号 " + revision;
        RealPlayerCommand.failure(source, "Could not process pending inventory. Check the server log.",
                message + record + "\n" + pendingFile(source.getServer(), owner));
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
        FixedCheckpointAux.failed(file, "offline-inventory recovery archive moved outside the native journal");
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
                throw new UnsafeRecoveryException("Pending inventory revision " + entry.revision() + " was already resolved for " + owner,
                        "该修订已有归档回执，已拒绝重复处理。请检查待合并物品和归档目录。", null);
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
            FixedCheckpointAux.failed(reservation, "offline-inventory recovery reservation created outside the native journal");
            channel.force(true);
        } catch (FileAlreadyExistsException interrupted) {
            throw new UnsafeRecoveryException("Pending inventory revision " + entry.revision()
                    + " may already have been applied. Reconcile the files manually before archiving this revision.",
                    "该修订可能已经应用，已拒绝再次写入。请人工核对存档和记录后再归档。", interrupted);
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
            FixedCheckpointAux.failed(file, "offline-inventory state changed outside the native journal");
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

    private static final class UnsafeRecoveryException extends IOException {
        private final String playerMessage;

        private UnsafeRecoveryException(String english, String playerMessage, IOException cause) {
            super(english, cause);
            this.playerMessage = playerMessage;
        }
    }
}
