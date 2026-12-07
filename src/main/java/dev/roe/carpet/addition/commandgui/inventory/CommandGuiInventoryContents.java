package dev.roe.carpet.addition.commandgui.inventory;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.BundleItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.ShulkerBoxBlock;

final class CommandGuiInventoryContents {
    private static final int MAX_NESTING = 16;
    private static final int MAX_VISITS = 8192;
    private static final int MAX_ITEM_TAG = 256 * 1024;
    private static final int MAX_TEMPLATE_CHARS = 256 * 1024;
    private static final int MAX_KEYS = 1024;
    private static final Set<String> PLACEHOLDERS = Set.of(
            "carpet-org-addition.item.placeholder", "carpet.inventory.item.placeholder");
    private static final String FIREWORKS = "minecraft:fireworks";

    record Contents(Map<String, Long> counts, Map<String, String> templates, List<String> warnings) {
        boolean complete() {
            return warnings.isEmpty();
        }
    }

    private final RegistryAccess registries;
    private final Map<String, Long> quantities = new LinkedHashMap<>();
    private final Map<String, String> templates = new LinkedHashMap<>();
    private final Set<String> warnings = new LinkedHashSet<>();
    private int visits;
    private int templateChars;

    private CommandGuiInventoryContents(RegistryAccess registries) {
        this.registries = registries;
    }

    static Contents online(ServerPlayer player) {
        var result = new CommandGuiInventoryContents(player.registryAccess());
        for (ItemStack stack : player.getInventory().getNonEquipmentItems()) {
            result.walk(stack, 1, 0);
        }
        for (EquipmentSlot slot : EquipmentSlot.VALUES) {
            if (slot != EquipmentSlot.MAINHAND) {
                result.walk(player.getItemBySlot(slot), 1, 0);
            }
        }
        return result.finish();
    }

    static Contents offline(CompoundTag saved, RegistryAccess registries) {
        var result = new CommandGuiInventoryContents(registries);
        Tag packing = saved.get("Inventory");
        Tag worn = saved.get("equipment");
        if (packing instanceof ListTag list && list.size() <= 64) {
            var occupied = new LinkedHashSet<Integer>();
            for (Tag entry : list) {
                if (!(entry instanceof CompoundTag item)) {
                    result.warn("Invalid entry in saved inventory");
                    continue;
                }
                int slot = item.getIntOr("Slot", Integer.MIN_VALUE);
                if (slot != Integer.MIN_VALUE && !occupied.add(slot)) {
                    result.warn("A saved inventory slot appears twice");
                    continue;
                }
                if (worn != null && (slot == -106 || slot == 150 || slot >= 100 && slot <= 103)) {
                    result.warn("Overlapping saved equipment representations");
                    continue;
                }
                result.decode(item);
            }
        } else if (packing != null) {
            result.warn("Invalid or oversized saved inventory");
        }
        if (worn instanceof CompoundTag gear && gear.size() <= EquipmentSlot.VALUES.size()) {
            for (String slot : gear.keySet()) {
                if (slot.equals("mainhand") && packing != null) {
                    result.warn("Saved equipment duplicates the main hand");
                    continue;
                }
                if (gear.get(slot) instanceof CompoundTag raw) {
                    result.decode(raw);
                } else {
                    result.warn("Invalid item in saved equipment");
                }
            }
        } else if (worn != null) {
            result.warn("Invalid or oversized saved equipment");
        }
        return result.finish();
    }

    static Contents unavailable(String reason) {
        return new Contents(Map.of(), Map.of(), List.of(reason));
    }

    private Contents finish() {
        return new Contents(Map.copyOf(quantities), Map.copyOf(templates), List.copyOf(warnings));
    }

    private void decode(CompoundTag raw) {
        if (raw.contains("tag")) {
            warn("Legacy item components require an in-game data upgrade");
            return;
        }
        if (raw.sizeInBytes() > MAX_ITEM_TAG) {
            warn("A saved item exceeds the component budget");
            return;
        }
        int count = raw.getIntOr("count", raw.getIntOr("Count", 1));
        if (count <= 0 || count > 99) {
            warn("A saved item has an unsupported count");
            return;
        }
        CompoundTag tag = raw.copy();
        tag.remove("Slot");
        tag.remove("slot");
        tag.remove("Count");
        tag.putInt("count", count);
        try {
            var decoded = ItemStack.CODEC.parse(registries.createSerializationContext(NbtOps.INSTANCE), tag).result();
            if (decoded.isEmpty() || decoded.get().isEmpty()) {
                warn("An item or its components could not be decoded");
            } else {
                walk(decoded.get(), 1, 0);
            }
        } catch (RuntimeException | StackOverflowError invalid) {
            warn("An item or its components could not be decoded");
        }
    }

    private void walk(ItemStack stack, long multiplier, int depth) {
        if (stack.isEmpty() || isControl(stack)) {
            return;
        }
        if (++visits > MAX_VISITS || depth > MAX_NESTING) {
            warn("Container traversal budget exceeded");
            return;
        }
        try {
            long quantity = Math.multiplyExact(multiplier, stack.getCount());
            if (stack.getItem() instanceof BlockItem block && block.getBlock() instanceof ShulkerBoxBlock) {
                var contents = stack.get(DataComponents.CONTAINER);
                if (contents != null && expand(contents.nonEmptyItems(), quantity, depth)) {
                    return;
                }
            } else if (stack.getItem() instanceof BundleItem) {
                var contents = stack.get(DataComponents.BUNDLE_CONTENTS);
                if (contents != null && expand(contents.items(), quantity, depth)) {
                    return;
                }
            }
            count(stack, quantity);
        } catch (ArithmeticException invalid) {
            warn("An item quantity exceeds the index range");
        } catch (RuntimeException | StackOverflowError invalid) {
            warn("An item or its components could not be counted");
        }
    }

    private boolean expand(Iterable<net.minecraft.world.item.ItemStackTemplate> children, long count, int depth) {
        var iterator = children.iterator();
        if (!iterator.hasNext()) {
            return false;
        }
        while (iterator.hasNext() && visits <= MAX_VISITS) {
            walk(iterator.next().create(), count, depth + 1);
        }
        return true;
    }

    private static boolean isControl(ItemStack stack) {
        var custom = stack.get(DataComponents.CUSTOM_DATA);
        if (custom != null) {
            var values = custom.copyTag();
            if (values.getBooleanOr("GcaClear", false)
                    || values.getBooleanOr("carpet-org-addition:button_item", false)) {
                return true;
            }
        }
        var name = stack.get(DataComponents.CUSTOM_NAME);
        return name != null && name.getContents() instanceof TranslatableContents translated
                && PLACEHOLDERS.contains(translated.getKey());
    }

    private void count(ItemStack item, long quantity) {
        String type = BuiltInRegistries.ITEM.getKey(item.getItem()).toString();
        if (item.getComponentsPatch().isEmpty() && !item.is(Items.FIREWORK_ROCKET)) {
            add(type, quantity);
            return;
        }
        var raw = ItemStack.CODEC.encodeStart(registries.createSerializationContext(NbtOps.INSTANCE),
                item.copyWithCount(1)).getOrThrow();
        if (!(raw instanceof CompoundTag tag) || tag.sizeInBytes() > MAX_ITEM_TAG) {
            warn("An item exceeds the component template budget");
            return;
        }
        CompoundTag components = tag.getCompoundOrEmpty("components");
        String key;
        if (item.is(Items.FIREWORK_ROCKET) && isFlightOnly(components, item)) {
            var fireworks = item.get(DataComponents.FIREWORKS);
            int flight = fireworks == null ? 0 : Math.clamp(fireworks.flightDuration(), 0, 255);
            key = type + "|flight=" + flight;
        } else {
            key = components.isEmpty() ? type : type + "|components=" + sha256(canonical(components, 0));
        }
        if (!key.equals(type) && !templates.containsKey(key)) {
            String template = tag.toString();
            if (templateChars + template.length() > MAX_TEMPLATE_CHARS) {
                warn("Inventory component templates exceed the account budget");
                return;
            }
            templates.put(key, template);
            templateChars += template.length();
        }
        add(key, quantity);
    }

    private void add(String key, long quantity) {
        if (!quantities.containsKey(key) && quantities.size() >= MAX_KEYS) {
            warn("Inventory has too many different items");
            return;
        }
        quantities.merge(key, quantity, Math::addExact);
    }

    private static boolean isFlightOnly(CompoundTag patch, ItemStack stack) {
        for (String name : patch.keySet()) {
            if (!name.equals(FIREWORKS) && !name.equals("!" + FIREWORKS)) {
                return false;
            }
        }
        var fireworks = stack.get(DataComponents.FIREWORKS);
        return fireworks == null || fireworks.explosions().isEmpty();
    }

    /** The wire v1 hash uses sorted compound keys and preserves list order and NBT scalar types. */
    private static String canonical(Tag value, int depth) {
        if (depth > 64) {
            throw new IllegalArgumentException("The component template is nested too deeply");
        }
        if (value instanceof CompoundTag object) {
            var fields = new ArrayList<>(object.keySet());
            fields.sort(String::compareTo);
            var text = new StringBuilder("{");
            for (String field : fields) {
                text.append(StringTag.valueOf(field)).append(':');
                text.append(canonical(object.get(field), depth + 1)).append(';');
            }
            return text.append('}').toString();
        }
        if (value instanceof ListTag array) {
            var text = new StringJoiner(";", "[", array.isEmpty() ? "]" : ";]");
            for (Tag item : array) {
                text.add(canonical(item, depth + 1));
            }
            return text.toString();
        }
        return value.toString();
    }

    private static String sha256(String source) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(source.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("SHA-256 is unavailable", unavailable);
        }
    }

    private void warn(String message) {
        if (warnings.size() < 16) {
            warnings.add(message);
        }
    }
}
