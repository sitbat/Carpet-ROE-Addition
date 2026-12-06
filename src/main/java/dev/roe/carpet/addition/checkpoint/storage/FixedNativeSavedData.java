package dev.roe.carpet.addition.checkpoint.storage;

import dev.roe.carpet.addition.villager.VillagerTradeOnly;
import java.io.IOException;
import java.util.IdentityHashMap;
import java.util.Map;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.server.bossevents.CustomBossEvents;
import net.minecraft.world.RandomSequences;
import net.minecraft.world.Stopwatches;
import net.minecraft.world.clock.ServerClockManager;
import net.minecraft.world.entity.raid.Raids;
import net.minecraft.world.level.TicketStorage;
import net.minecraft.world.level.border.WorldBorder;
import net.minecraft.world.level.dimension.end.EnderDragonFight;
import net.minecraft.world.level.gamerules.GameRuleMap;
import net.minecraft.world.level.levelgen.WorldGenSettings;
import net.minecraft.world.level.saveddata.SavedData;
import net.minecraft.world.level.saveddata.SavedDataType;
import net.minecraft.world.level.saveddata.WeatherData;
import net.minecraft.world.level.saveddata.WanderingTraderData;
import net.minecraft.world.level.saveddata.maps.MapIndex;
import net.minecraft.world.level.saveddata.maps.MapItemSavedData;
import net.minecraft.world.level.timers.TimerQueue;
import net.minecraft.world.scores.ScoreboardSaveData;

/** Only reviewed SavedData codecs are called in the game-thread cut. */
final class FixedNativeSavedData {
    private static final String COMMAND_OWNER = "net.minecraft.world.level.storage.CommandStorage$Container";
    private static final String ATTACHMENT_OWNER = "net.fabricmc.fabric.impl.attachment.AttachmentSavedData";
    private static final String ATTACHMENT_TARGET = "net.fabricmc.fabric.impl.attachment.AttachmentTargetImpl";

    private FixedNativeSavedData() {}

    private static final class Owners {
        private static final Map<SavedDataType<?>, Class<? extends SavedData>> TYPES = types();

        private static Map<SavedDataType<?>, Class<? extends SavedData>> types() {
            var result = new IdentityHashMap<SavedDataType<?>, Class<? extends SavedData>>();
            result.put(CustomBossEvents.TYPE, CustomBossEvents.class);
            result.put(EnderDragonFight.TYPE, EnderDragonFight.class);
            result.put(GameRuleMap.TYPE, GameRuleMap.class);
            result.put(MapIndex.TYPE, MapIndex.class);
            result.put(Raids.TYPE, Raids.class);
            result.put(RandomSequences.TYPE, RandomSequences.class);
            result.put(ScoreboardSaveData.TYPE, ScoreboardSaveData.class);
            result.put(ServerClockManager.TYPE, ServerClockManager.class);
            result.put(Stopwatches.TYPE, Stopwatches.class);
            result.put(TicketStorage.TYPE, TicketStorage.class);
            result.put(TimerQueue.TYPE, TimerQueue.class);
            result.put(VillagerTradeOnly.TYPE, VillagerTradeOnly.class);
            result.put(WanderingTraderData.TYPE, WanderingTraderData.class);
            result.put(WeatherData.TYPE, WeatherData.class);
            result.put(WorldBorder.TYPE, WorldBorder.class);
            result.put(WorldGenSettings.TYPE, WorldGenSettings.class);
            return result;
        }
    }

    static String expectedType(SavedDataType<?> type) throws IOException {
        var known = Owners.TYPES.get(type);
        if (known != null) {
            return known.getName();
        }
        String path = type.id().getPath();
        if (type.id().getNamespace().equals("minecraft") && isMapEntry(path)
                && type.codec() == MapItemSavedData.CODEC) {
            return MapItemSavedData.class.getName();
        }
        if (path.equals("command_storage")) {
            try {
                var field = Class.forName(COMMAND_OWNER).getDeclaredField("CODEC");
                if (field.trySetAccessible() && type.codec() == field.get(null)) {
                    return COMMAND_OWNER;
                }
            } catch (ReflectiveOperationException failure) {
                throw new IOException("Cannot verify the native command storage codec", failure);
            }
        }
        throw new IOException("SavedData has an unreviewed writer: " + type.id());
    }

    static boolean isMapEntry(String path) {
        if (path.startsWith("map_")) {
            return path.substring("map_".length()).matches("[0-9]+");
        }
        if (!path.startsWith("maps/")) {
            return false;
        }
        String id = path.substring("maps/".length());
        try {
            return Integer.toString(Integer.parseInt(id)).equals(id);
        } catch (NumberFormatException ignored) {
            return false;
        }
    }

    static CompoundTag emptyAttachments(SavedData data) throws IOException {
        if (!data.getClass().getName().equals(ATTACHMENT_OWNER) || data.isDirty()) {
            throw new IOException("Persistent Fabric attachments have no verified capture owner");
        }
        try {
            var target = data.getClass().getDeclaredField("target");
            if (!target.trySetAccessible()) {
                throw new IOException("Cannot verify the Fabric attachment target");
            }
            var holdsPersistent = Class.forName(ATTACHMENT_TARGET).getMethod("fabric_hasPersistentAttachments");
            if ((boolean) holdsPersistent.invoke(target.get(data))) {
                throw new IOException("Persistent Fabric attachments have no verified capture owner");
            }
        } catch (ReflectiveOperationException failure) {
            throw new IOException("Cannot verify the Fabric attachment target", failure);
        }
        var file = NbtUtils.addCurrentDataVersion(new CompoundTag());
        file.put("data", new CompoundTag());
        return file;
    }
}
