package dev.roe.carpet.addition.checkpoint;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Map;
import java.util.UUID;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.item.Item;

final class GcaFakePlayerCheckpoint {
    private static final String FIELD = "gca_tool_replacement";
    private static final String TOOL_CLASS = "dev.dubhe.gugle.carpet.tools.player.FakePlayerAutoReplaceTool";
    private static Adapter adapter;

    private GcaFakePlayerCheckpoint() {
    }

    static void capture(ServerPlayer actor, CompoundTag entry) {
        if (!FabricLoader.getInstance().isModLoaded("gca")) {
            return;
        }
        try {
            Adapter access = access();
            Object pending = access.pending().get(actor.getUUID());
            if (pending == null) {
                return;
            }
            Item item = (Item) access.item().invoke(pending);
            EquipmentSlot slot = (EquipmentSlot) access.slot().invoke(pending);
            CompoundTag replacement = new CompoundTag();
            replacement.putString("item", BuiltInRegistries.ITEM.getKey(item).toString());
            replacement.putString("slot", slot.getSerializedName());
            entry.put(FIELD, replacement);
        } catch (ReflectiveOperationException exception) {
            throw incompatible(exception);
        }
    }

    static Runnable prepare(ServerPlayer actor, CompoundTag entry) {
        if (!entry.contains(FIELD)) {
            return () -> {};
        }
        if (!FabricLoader.getInstance().isModLoaded("gca")) {
            throw new IllegalStateException("Saved fake-player tool replacement requires GCA");
        }
        CompoundTag replacement = entry.getCompound(FIELD).orElseThrow();
        Identifier id = Identifier.tryParse(replacement.getString("item").orElseThrow());
        Item item = id == null ? null : BuiltInRegistries.ITEM.getOptional(id).orElse(null);
        EquipmentSlot slot = EquipmentSlot.byName(replacement.getString("slot").orElseThrow());
        if (item == null || slot == null) {
            throw new IllegalStateException("Invalid GCA fake-player tool replacement");
        }
        try {
            Adapter access = access();
            Object pending = access.constructor().newInstance(item, slot);
            UUID uuid = actor.getUUID();
            return () -> access.pending().put(uuid, pending);
        } catch (ReflectiveOperationException exception) {
            throw incompatible(exception);
        }
    }

    @SuppressWarnings("unchecked")
    private static Adapter access() throws ReflectiveOperationException {
        if (adapter == null) {
            Class<?> tool = Class.forName(TOOL_CLASS);
            Class<?> replacement = Class.forName(TOOL_CLASS + "$ReplaceInfo");
            Field map = tool.getDeclaredField("FAKE_PLAYER_TOOL_MAP");
            Constructor<?> constructor = replacement.getDeclaredConstructor(Item.class, EquipmentSlot.class);
            Method item = replacement.getDeclaredMethod("item");
            Method slot = replacement.getDeclaredMethod("slot");
            map.setAccessible(true);
            constructor.setAccessible(true);
            item.setAccessible(true);
            slot.setAccessible(true);
            adapter = new Adapter((Map<UUID, Object>) map.get(null), constructor, item, slot);
        }
        return adapter;
    }

    private static IllegalStateException incompatible(ReflectiveOperationException exception) {
        return new IllegalStateException("Unsupported GCA fake-player tool replacement queue", exception);
    }

    private record Adapter(Map<UUID, Object> pending, Constructor<?> constructor, Method item, Method slot) {
    }
}
