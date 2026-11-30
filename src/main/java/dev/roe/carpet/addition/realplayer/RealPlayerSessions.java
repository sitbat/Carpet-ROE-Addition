package dev.roe.carpet.addition.realplayer;

import carpet.patches.EntityPlayerMPFake;
import carpet.patches.FakeClientConnection;
import carpet.utils.CommandHelper;
import com.mojang.authlib.GameProfile;
import com.mojang.logging.LogUtils;
import dev.roe.carpet.addition.CarpetRoeSettings;
import dev.roe.carpet.addition.mixin.FakePlayerFactory;
import dev.roe.carpet.addition.mixin.RealPlayerLoginAccessor;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.UUIDUtil;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.nbt.Tag;
import net.minecraft.network.Connection;
import net.minecraft.network.DisconnectionDetails;
import net.minecraft.network.PacketListener;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ClientInformation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.server.network.ServerConfigurationPacketListenerImpl;
import net.minecraft.server.players.PlayerList;
import net.minecraft.util.ProblemReporter;
import net.minecraft.util.datafix.DataFixTypes;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.level.storage.TagValueInput;
import net.minecraft.world.level.storage.TagValueOutput;
import net.minecraft.world.phys.Vec2;
import net.minecraft.world.phys.Vec3;
import org.slf4j.Logger;

public final class RealPlayerSessions {
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final List<String> ITEM_TAGS = List.of("Inventory", "equipment", "EnderItems");
    private static final Map<UUID, Session> SESSIONS = new HashMap<>();
    private static final Map<ServerPlayer, Viewer> VIEWERS = new IdentityHashMap<>();

    private RealPlayerSessions() {}

    public static boolean canUse(CommandSourceStack source) {
        return !(source.getEntity() instanceof EntityPlayerMPFake)
                && CommandHelper.canUseCommand(source, CarpetRoeSettings.commandRealPlayer);
    }

    public static boolean isManaged(ServerPlayer player) {
        return sessionOf(player) != null;
    }

    public static boolean canAccess(ServerPlayer actor, ServerPlayer target) {
        Session session = sessionOf(target);
        return session != null && !session.removing && canUse(actor.createCommandSourceStack());
    }

    public static boolean canModifyOpenMenu(ServerPlayer actor) {
        Viewer viewer = VIEWERS.get(actor);
        return viewer == null || viewer.menu != actor.containerMenu || canAccess(actor, viewer.session.player);
    }

    public static boolean isViewingManagedMenu(ServerPlayer actor) {
        Viewer viewer = VIEWERS.get(actor);
        return viewer != null && viewer.menu == actor.containerMenu;
    }

    public static void recordViewer(ServerPlayer actor, ServerPlayer target) {
        Session session = sessionOf(target);
        if (session != null) {
            VIEWERS.put(actor, new Viewer(session, actor.containerMenu));
        }
    }

    public static Component spawn(CommandSourceStack source, GameProfile profile, Vec3 position, Vec2 rotation) {
        MinecraftServer server = source.getServer();
        PlayerList players = server.getPlayerList();
        if (SESSIONS.containsKey(profile.id()) || players.getPlayer(profile.id()) != null
                || players.getPlayerByName(profile.name()) != null || isJoining(server, profile)) {
            return Component.literal("That player already has an active session.");
        }

        Path dataFile = server.getWorldPath(LevelResource.PLAYER_DATA_DIR).resolve(profile.id() + ".dat");
        if (!Files.isRegularFile(dataFile)) {
            return Component.literal("There is no saved player data for that verified profile.");
        }
        CompoundTag saved;
        CompoundTag original;
        try {
            saved = NbtIo.readCompressed(dataFile, NbtAccounter.unlimitedHeap());
            original = DataFixTypes.PLAYER.updateToCurrentVersion(server.getFixerUpper(), saved, NbtUtils.getDataVersion(saved));
        } catch (IOException | RuntimeException exception) {
            LOGGER.error("Could not read managed player data {}", profile.id(), exception);
            return Component.literal("The saved player data could not be loaded.");
        }
        if (original.read("UUID", UUIDUtil.CODEC).filter(profile.id()::equals).isEmpty()) {
            return Component.literal("The saved player data does not match that verified profile.");
        }

        CompoundTag initialItems = new CompoundTag();
        copyItems(original, initialItems);
        ClientInformation client = ClientInformation.createDefault();
        EntityPlayerMPFake player = FakePlayerFactory.create(server, source.getLevel(), profile, client, false);
        CompoundTag initialSnapshot;
        try {
            ProblemReporter.Collector problems = new ProblemReporter.Collector(player.problemPath());
            player.load(TagValueInput.create(problems, player.registryAccess(), initialItems));
            if (!problems.isEmpty()) {
                LOGGER.error("Could not load managed player inventory {}: {}", profile.id(), problems.getReport());
                return Component.literal("The saved inventory contains data that could not be read.");
            }
            initialSnapshot = captureItems(player);
        } catch (RuntimeException exception) {
            LOGGER.error("Could not prepare managed player inventory {}", profile.id(), exception);
            return Component.literal("The saved inventory could not be prepared.");
        }
        player.setNoGravity(true);
        player.fixStartingPosition = () -> player.snapTo(position, rotation.y, rotation.x);
        player.fixStartingPosition.run();

        Session session = new Session(player, dataFile, original, saved, initialSnapshot);
        SESSIONS.put(profile.id(), session);
        try {
            players.placeNewPlayer(new FakeClientConnection(PacketFlow.SERVERBOUND), player,
                    CommonListenerCookie.createInitial(profile, false));
        } catch (RuntimeException exception) {
            LOGGER.error("Could not place managed player {}", profile.id(), exception);
            if (players.getPlayer(profile.id()) == player && player.connection != null) {
                close(session);
            } else {
                SESSIONS.remove(profile.id(), session);
            }
            return Component.literal("The fake player could not be placed.");
        }
        return null;
    }

    private static boolean isJoining(MinecraftServer server, GameProfile target) {
        for (Connection connection : List.copyOf(server.getConnection().getConnections())) {
            if (!connection.isConnected()) {
                continue;
            }
            PacketListener listener = connection.getPacketListener();
            GameProfile profile = null;
            if (listener instanceof ServerConfigurationPacketListenerImpl configuration) {
                profile = configuration.getOwner();
            } else if (listener instanceof RealPlayerLoginAccessor login) {
                profile = login.roe$authenticatedProfile();
            }
            if (profile != null && (target.id().equals(profile.id()) || target.name().equalsIgnoreCase(profile.name()))) {
                return true;
            }
        }
        return false;
    }

    public static ServerPlayer findByName(PlayerList players, String name) {
        ServerPlayer player = players.getPlayerByName(name);
        if (player != null && isManaged(player)) {
            return player;
        }
        return null;
    }

    public static boolean despawn(ServerPlayer player) {
        Session session = sessionOf(player);
        return session != null && close(session);
    }

    public static boolean handOff(UUID id) {
        Session session = SESSIONS.get(id);
        return session == null || close(session);
    }

    public static ServerPlayer joiningReplacement(UUID id) {
        Session session = SESSIONS.get(id);
        return session == null ? null : session.player;
    }

    public static boolean hasNameConflict(String name, UUID id) {
        for (Session session : SESSIONS.values()) {
            if (!id.equals(session.player.getUUID()) && name.equalsIgnoreCase(session.player.getGameProfile().name())) {
                return true;
            }
        }
        return false;
    }

    public static boolean saveManaged(ServerPlayer player) {
        Session session = sessionOf(player);
        if (session == null) {
            return false;
        }
        if (!session.removing) {
            saveItems(session);
        }
        return true;
    }

    public static boolean prepareRemoval(ServerPlayer player) {
        Session session = sessionOf(player);
        return session == null || prepareRemoval(session);
    }

    public static void forget(ServerPlayer player) {
        VIEWERS.remove(player);
        Session session = sessionOf(player);
        if (session != null) {
            SESSIONS.remove(player.getUUID(), session);
        }
    }

    public static void closeBeforeShutdown(MinecraftServer server) {
        for (Session session : List.copyOf(SESSIONS.values())) {
            if (session.player.level().getServer() == server) {
                close(session);
            }
        }
    }

    public static void discardClosedViewers() {
        if (VIEWERS.isEmpty()) {
            return;
        }
        for (ServerPlayer actor : new ArrayList<>(VIEWERS.keySet())) {
            Viewer viewer = VIEWERS.get(actor);
            if (actor.containerMenu != viewer.menu) {
                VIEWERS.remove(actor);
            } else if (!canAccess(actor, viewer.session.player)) {
                VIEWERS.remove(actor);
                actor.closeContainer();
            }
        }
    }

    public static void settleCarriedItemsBeforeSave() {
        if (VIEWERS.isEmpty()) {
            return;
        }
        for (ServerPlayer actor : new ArrayList<>(VIEWERS.keySet())) {
            Viewer viewer = VIEWERS.get(actor);
            if (actor.containerMenu == viewer.menu && !viewer.menu.getCarried().isEmpty()) {
                VIEWERS.remove(actor);
                actor.closeContainer();
            }
        }
    }

    private static Session sessionOf(ServerPlayer player) {
        Session session = SESSIONS.get(player.getUUID());
        return session != null && session.player == player ? session : null;
    }

    private static boolean close(Session session) {
        if (!prepareRemoval(session)) {
            return false;
        }
        session.player.connection.onDisconnect(new DisconnectionDetails(Component.literal("Inventory session ended")));
        return sessionOf(session.player) == null;
    }

    private static boolean prepareRemoval(Session session) {
        if (session.removing) {
            return true;
        }
        for (ServerPlayer actor : new ArrayList<>(VIEWERS.keySet())) {
            Viewer viewer = VIEWERS.get(actor);
            if (viewer.session == session) {
                VIEWERS.remove(actor);
                if (actor.containerMenu == viewer.menu) {
                    actor.closeContainer();
                }
            }
        }
        if (!saveItems(session)) {
            return false;
        }
        session.removing = true;
        return true;
    }

    private static boolean saveItems(Session session) {
        try {
            CompoundTag items = captureItems(session.player);
            CompoundTag onDisk = NbtIo.readCompressed(session.dataFile, NbtAccounter.unlimitedHeap());
            if (!session.diskSnapshot.equals(onDisk)) {
                LOGGER.error("Player data changed outside the inventory session for {}", session.player.getUUID());
                return false;
            }
            if (items.equals(session.lastSavedItems)) {
                return true;
            }
            CompoundTag updated = session.original.copy();
            copyItems(items, updated);
            NbtUtils.addCurrentDataVersion(updated);
            Path temporary = Files.createTempFile(session.dataFile.getParent(), "player-inventory-", ".tmp");
            try {
                NbtIo.writeCompressed(updated, temporary);
                Files.move(temporary, session.dataFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(temporary);
            }
            session.diskSnapshot = updated;
            session.lastSavedItems = items;
            return true;
        } catch (IOException | RuntimeException exception) {
            LOGGER.error("Could not save managed player inventory {}", session.player.getUUID(), exception);
            return false;
        }
    }

    private static CompoundTag captureItems(ServerPlayer player) {
        ProblemReporter.Collector problems = new ProblemReporter.Collector(player.problemPath());
        TagValueOutput output = TagValueOutput.createWithContext(problems, player.registryAccess());
        player.saveWithoutId(output);
        if (!problems.isEmpty()) {
            throw new IllegalStateException(problems.getReport());
        }
        CompoundTag items = new CompoundTag();
        copyItems(output.buildResult(), items);
        return items;
    }

    private static void copyItems(CompoundTag from, CompoundTag to) {
        for (String key : ITEM_TAGS) {
            Tag value = from.get(key);
            if (value == null) {
                to.remove(key);
            } else {
                to.put(key, value.copy());
            }
        }
    }

    private static final class Session {
        private final EntityPlayerMPFake player;
        private final Path dataFile;
        private final CompoundTag original;
        private CompoundTag diskSnapshot;
        private CompoundTag lastSavedItems;
        private boolean removing;

        private Session(EntityPlayerMPFake player, Path dataFile, CompoundTag original, CompoundTag diskSnapshot,
                        CompoundTag lastSavedItems) {
            this.player = player;
            this.dataFile = dataFile;
            this.original = original;
            this.diskSnapshot = diskSnapshot;
            this.lastSavedItems = lastSavedItems;
        }
    }

    private record Viewer(Session session, AbstractContainerMenu menu) {}
}
