package dev.roe.carpet.addition.checkpoint.storage;

import dev.roe.carpet.addition.checkpoint.storage.CheckpointEntityPoi.Slot;
import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import net.minecraft.core.UUIDUtil;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.world.level.ChunkPos;

/**
 * Validates one materialized archive on its worker. Include every final entity slot and player file,
 * including the untouched parts of the sealed baseline, in the same instance.
 */
public final class CheckpointEntityOwnership {
    private static final int MAX_TREE_DEPTH = 64;
    private final Map<UUID, Object> owners = new HashMap<>();

    public void addEntitySlot(Slot slot, CompoundTag payload) throws IOException {
        if (slot.lane() != CheckpointEntityPoi.Lane.ENTITIES) {
            throw new IllegalArgumentException("Only entity slots carry entity ownership");
        }
        if (payload == null) {
            return;
        }
        if (!payload.read("Position", ChunkPos.CODEC).filter(slot.position()::equals).isPresent()) {
            throw new IOException("Entity slot position does not match its owner " + slot);
        }
        var roots = payload.getList("Entities")
                .orElseThrow(() -> new IOException("Entity slot has no native root list at " + slot));
        for (Tag root : roots) {
            claim(root, slot, null, 0);
        }
    }

    public void addPlayerFile(UUID player, CompoundTag payload) throws IOException {
        if (payload.contains("ender_pearls")) {
            var pearls = payload.getList("ender_pearls")
                    .orElseThrow(() -> new IOException("Malformed tracked ender pearl list for player " + player));
            for (Tag pearl : pearls) {
                claim(pearl, player, null, 0);
            }
        }
        if (!payload.contains("RootVehicle")) {
            return;
        }
        var vehicle = payload.getCompound("RootVehicle")
                .orElseThrow(() -> new IOException("Malformed RootVehicle for player " + player));
        var root = vehicle.getCompound("Entity")
                .orElseThrow(() -> new IOException("Missing RootVehicle entity for player " + player));
        var attachment = vehicle.read("Attach", UUIDUtil.CODEC)
                .orElseThrow(() -> new IOException("Missing RootVehicle attachment for player " + player));
        if (!claim(root, player, attachment, 0)) {
            throw new IOException("RootVehicle attachment is outside its persisted tree for player " + player);
        }
    }

    private boolean claim(Tag raw, Object owner, UUID expectedAttachment, int depth) throws IOException {
        if (depth == MAX_TREE_DEPTH || !(raw instanceof CompoundTag entity) || entity.contains("Riding")) {
            throw new IOException("Unsupported entity tree in " + owner);
        }
        UUID id = readEntityId(entity, owner);
        Object previous = owners.putIfAbsent(id, owner);
        if (previous != null) {
            throw new IOException("Entity " + id + " has more than one persisted owner: " + previous + " and " + owner);
        }
        boolean attachmentFound = id.equals(expectedAttachment);
        if (entity.contains("Passengers")) {
            var passengers = entity.getList("Passengers")
                    .orElseThrow(() -> new IOException("Malformed passenger list in " + owner));
            for (Tag passenger : passengers) {
                attachmentFound |= claim(passenger, owner, expectedAttachment, depth + 1);
            }
        }
        return attachmentFound;
    }

    private static UUID readEntityId(CompoundTag entity, Object owner) throws IOException {
        var id = entity.read("UUID", UUIDUtil.CODEC);
        if (id.isPresent()) {
            return id.orElseThrow();
        }
        var high = entity.getLong("UUIDMost");
        var low = entity.getLong("UUIDLeast");
        if (high.isPresent() && low.isPresent()) {
            return new UUID(high.orElseThrow(), low.orElseThrow());
        }
        throw new IOException("Missing entity UUID in " + owner);
    }
}
