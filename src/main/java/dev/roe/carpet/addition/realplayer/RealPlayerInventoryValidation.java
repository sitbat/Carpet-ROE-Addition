package dev.roe.carpet.addition.realplayer;

import com.mojang.serialization.DataResult;
import com.mojang.serialization.DynamicOps;
import java.io.IOException;
import java.util.Set;
import net.minecraft.nbt.ByteTag;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.LongTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.NumericTag;
import net.minecraft.nbt.ShortTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.ItemStackWithSlot;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.PlayerEnderChestContainer;
import net.minecraft.world.item.ItemStack;

final class RealPlayerInventoryValidation {
    private static final int ENDER_CHEST_SIZE = new PlayerEnderChestContainer().getContainerSize();
    private static final Set<String> SECTIONS = Set.of("Inventory", "equipment", "EnderItems");
    private static final Set<String> STACK_FIELDS = Set.of("id", "count", "components");
    private static final Set<String> SLOTTED_STACK_FIELDS = Set.of("Slot", "id", "count", "components");

    private RealPlayerInventoryValidation() {}

    static void validate(MinecraftServer server, CompoundTag base, CompoundTag proposed) throws IOException {
        var ops = server.registryAccess().createSerializationContext(NbtOps.INSTANCE);
        validateSection(ops, base, "base_items");
        validateSection(ops, proposed, "proposed_items");
    }

    private static void validateSection(DynamicOps<Tag> ops, CompoundTag items, String path) throws IOException {
        if (!SECTIONS.containsAll(items.keySet())) {
            throw invalid(path, "unexpected inventory field");
        }
        validateSlots(ops, items.get("Inventory"), path + ".Inventory", Inventory.INVENTORY_SIZE, false);
        validateSlots(ops, items.get("EnderItems"), path + ".EnderItems", ENDER_CHEST_SIZE, true);
        Tag equipment = items.get("equipment");
        if (equipment == null) {
            return;
        }
        String equipmentPath = path + ".equipment";
        if (!(equipment instanceof CompoundTag slots)) {
            throw invalid(equipmentPath, "expected an equipment compound");
        }
        for (String slot : slots.keySet()) {
            String slotPath = equipmentPath + "." + slot;
            require(EquipmentSlot.CODEC.parse(ops, StringTag.valueOf(slot)), slotPath);
            CompoundTag stackTag = validateStackFields(slots.get(slot), STACK_FIELDS, slotPath);
            ItemStack stack = require(ItemStack.CODEC.parse(ops, stackTag), slotPath);
            validateStack(stack, slotPath, false);
        }
    }

    private static void validateSlots(DynamicOps<Tag> ops, Tag tag, String path, int size, boolean enderChest) throws IOException {
        if (tag == null) {
            return;
        }
        if (!(tag instanceof ListTag entries) || entries.size() > size) {
            throw invalid(path, "expected a list with at most " + size + " occupied slots");
        }
        boolean[] seen = new boolean[size];
        for (int index = 0; index < entries.size(); index++) {
            String slotPath = path + "[" + index + "]";
            CompoundTag stackTag = validateStackFields(entries.get(index), SLOTTED_STACK_FIELDS, slotPath);
            long rawSlot = integer(stackTag.get("Slot"));
            if (rawSlot < 0 || rawSlot >= size) {
                throw invalid(slotPath, "expected a slot from 0 to " + (size - 1));
            }
            ItemStackWithSlot stack = require(ItemStackWithSlot.CODEC.parse(ops, stackTag), slotPath);
            if (stack.slot() != rawSlot || seen[stack.slot()]) {
                throw invalid(slotPath, "invalid or duplicate slot " + rawSlot);
            }
            seen[stack.slot()] = true;
            validateStack(stack.stack(), slotPath, enderChest);
        }
    }

    private static CompoundTag validateStackFields(Tag tag, Set<String> fields, String path) throws IOException {
        if (!(tag instanceof CompoundTag stack) || !fields.containsAll(stack.keySet())) {
            throw invalid(path, "expected a compound with the serialized stack fields");
        }
        Tag count = stack.get("count");
        if (count != null && (integer(count) < 1 || integer(count) > 99)) {
            throw invalid(path, "expected a serialized stack count from 1 to 99");
        }
        return stack;
    }

    private static void validateStack(ItemStack stack, String path, boolean enderChest) throws IOException {
        if (stack.isEmpty()) {
            throw invalid(path, "an occupied slot cannot contain an empty stack");
        }
        // Ender chest loading calls SimpleContainer.setItem, which truncates oversized stacks.
        if (enderChest && stack.getCount() > stack.getMaxStackSize()) {
            throw invalid(path, "the ender chest would truncate this stack");
        }
    }

    private static long integer(Tag tag) {
        return tag instanceof ByteTag || tag instanceof ShortTag || tag instanceof IntTag || tag instanceof LongTag
                ? ((NumericTag) tag).longValue() : Long.MIN_VALUE;
    }

    private static <T> T require(DataResult<T> decoded, String path) throws IOException {
        return decoded.result().orElseThrow(() -> invalid(path,
                decoded.error().map(DataResult.Error::message).orElse("value could not be decoded")));
    }

    private static IOException invalid(String path, String reason) {
        return new IOException("Invalid pending inventory at " + path + ": " + reason);
    }
}
