package dev.roe.carpet.addition.villager;

import com.mojang.serialization.Codec;
import dev.roe.carpet.addition.CarpetRoeAddition;
import dev.roe.carpet.addition.CarpetRoeSettings;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.datafix.DataFixTypes;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.saveddata.SavedData;
import net.minecraft.world.level.saveddata.SavedDataType;

/** World-wide configuration, owned and read on the simulation thread. */
public final class VillagerTradeOnly extends SavedData {
    private static final Codec<VillagerTradeOnly> CODEC = Identifier.CODEC.listOf().fieldOf("blocks")
            .xmap(VillagerTradeOnly::new, VillagerTradeOnly::configuredBlocks).codec();
    public static final SavedDataType<VillagerTradeOnly> TYPE = new SavedDataType<>(
            Identifier.fromNamespaceAndPath(CarpetRoeAddition.ID, "villager_trade_only"),
            () -> new VillagerTradeOnly(List.of()), CODEC, DataFixTypes.SAVED_DATA_COMMAND_STORAGE);
    public static final Path ARCHIVE_FILE = TYPE.id().withSuffix(".dat").resolveAgainst(Path.of("data"));

    private static WorldConfiguration active;

    private record WorldConfiguration(MinecraftServer server, VillagerTradeOnly data) {}

    private final Set<Identifier> blocks;

    private VillagerTradeOnly(List<Identifier> blocks) {
        this.blocks = new HashSet<>(blocks);
    }

    public static void load(MinecraftServer server) {
        var saved = server.getDataStorage().get(TYPE);
        // Keep an unmodified world's configuration empty without creating a new file.
        active = new WorldConfiguration(server, saved == null ? TYPE.constructor().get() : saved);
    }

    public static void unload(MinecraftServer server) {
        if (active != null && active.server() == server) {
            active = null;
        }
    }

    public static boolean enabled(MinecraftServer server) {
        if (!CarpetRoeSettings.villagerTradeOnly) {
            return false;
        }
        var data = forServer(server);
        return data != null && !data.blocks.isEmpty();
    }

    public static boolean matches(MinecraftServer server, Block block) {
        var data = forServer(server);
        return data != null && data.blocks.contains(BuiltInRegistries.BLOCK.getKey(block));
    }

    static VillagerTradeOnly forServer(MinecraftServer server) {
        var current = active;
        return current != null && current.server() == server ? current.data() : null;
    }

    List<Identifier> configuredBlocks() {
        return blocks.stream().sorted().toList();
    }

    boolean addBlock(MinecraftServer server, Identifier id) {
        if (!blocks.add(id)) {
            return false;
        }
        server.getDataStorage().set(TYPE, this);
        return true;
    }

    boolean removeBlock(MinecraftServer server, Identifier id) {
        if (!blocks.remove(id)) {
            return false;
        }
        server.getDataStorage().set(TYPE, this);
        return true;
    }
}
