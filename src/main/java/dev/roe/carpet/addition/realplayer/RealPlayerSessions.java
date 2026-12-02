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

    public static boolean hasActiveSession(MinecraftServer server) {
        return SESSIONS.values().stream().anyMatch(session -> session.player.level().getServer() == server);
    }

    public static boolean hasPendingRecovery(MinecraftServer server, UUID owner) {
        return RealPlayerRecovery.hasPending(server, owner);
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

    static SpawnFailure spawn(CommandSourceStack source, GameProfile profile, Vec3 position, Vec2 rotation) {
        MinecraftServer server = source.getServer();
        PlayerList players = server.getPlayerList();
        if (SESSIONS.containsKey(profile.id()) || players.getPlayer(profile.id()) != null
                || players.getPlayerByName(profile.name()) != null || isJoining(server, profile)) {
            return SpawnFailure.ACTIVE;
        }

        if (RealPlayerRecovery.hasPending(server, profile.id())) {
            return SpawnFailure.PENDING;
        }
        Path dataFile = RealPlayerRecovery.playerFile(server, profile.id());
        if (!Files.isRegularFile(dataFile)) {
            return SpawnFailure.MISSING_DATA;
        }
        CompoundTag saved;
        CompoundTag original;
        try {
            saved = NbtIo.readCompressed(dataFile, NbtAccounter.unlimitedHeap());
            original = upgradePlayerData(server, saved);
        } catch (IOException | RuntimeException exception) {
            LOGGER.error("Could not read managed player data {}", profile.id(), exception);
            return SpawnFailure.UNREADABLE_DATA;
        }
        if (original.read("UUID", UUIDUtil.CODEC).filter(profile.id()::equals).isEmpty()) {
            return SpawnFailure.UUID_MISMATCH;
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
                return SpawnFailure.INVALID_ITEMS;
            }
            initialSnapshot = captureItems(player);
        } catch (RuntimeException exception) {
            LOGGER.error("Could not prepare managed player inventory {}", profile.id(), exception);
            return SpawnFailure.ITEM_PREPARATION_FAILED;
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
            return SpawnFailure.PLACEMENT_FAILED;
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

    static CloseResult despawn(ServerPlayer player) {
        Session session = sessionOf(player);
        return session == null ? CloseResult.NO_SESSION : close(session);
    }

    public static boolean handOff(MinecraftServer server, UUID id) {
        Session session = SESSIONS.get(id);
        return session == null ? !RealPlayerRecovery.hasPending(server, id) : close(session) == CloseResult.CLOSED;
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
        return session == null || prepareRemoval(session) == SaveResult.MERGED;
    }

    public static void forget(ServerPlayer player) {
        VIEWERS.remove(player);
        Session session = sessionOf(player);
        if (session != null) {
            SESSIONS.remove(player.getUUID(), session);
        }
    }

    public static void closeBeforeShutdown(MinecraftServer server) {
        for (Session session : sessionsOn(server)) {
            closeViewers(session);
            if (saveItems(session) == SaveResult.FAILED) {
                LOGGER.error("Server shutdown could not save or protect the inventory session for {}. "
                        + "Its remaining unsaved changes are still in memory.", session.player.getUUID());
            } else {
                remove(session);
            }
        }
    }

    public static void protectBeforeCheckpointStop(MinecraftServer server) throws IOException {
        settleCarriedItemsBeforeSave();
        List<String> failed = new ArrayList<>();
        for (Session session : sessionsOn(server)) {
            if (saveItems(session) == SaveResult.FAILED) {
                failed.add(session.player.getGameProfile().name());
            }
        }
        if (!failed.isEmpty()) {
            throw new CheckpointInventoryException(failed, RealPlayerRecovery.pendingDirectory(server));
        }
    }

    private static List<Session> sessionsOn(MinecraftServer server) {
        return SESSIONS.values().stream().filter(session -> session.player.level().getServer() == server).toList();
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

    private static CloseResult close(Session session) {
        return switch (prepareRemoval(session)) {
            case MERGED -> remove(session) ? CloseResult.CLOSED : CloseResult.REMOVAL_FAILED;
            case PROTECTED -> CloseResult.CONFLICT_PROTECTED;
            case UNCHANGED_CONFLICT -> CloseResult.CONFLICT_UNCHANGED;
            case WRITE_PROTECTED -> CloseResult.WRITE_PROTECTED;
            case ARCHIVE_FAILED -> CloseResult.ARCHIVE_FAILED;
            case FAILED -> CloseResult.SAVE_FAILED;
        };
    }

    private static boolean remove(Session session) {
        session.removing = true;
        session.player.connection.onDisconnect(new DisconnectionDetails(Component.literal("Inventory session ended")));
        return sessionOf(session.player) == null;
    }

    private static SaveResult prepareRemoval(Session session) {
        if (session.removing) {
            return SaveResult.MERGED;
        }
        closeViewers(session);
        SaveResult result = saveItems(session);
        if (result == SaveResult.MERGED) {
            session.removing = true;
        }
        return result;
    }

    private static void closeViewers(Session session) {
        for (ServerPlayer actor : new ArrayList<>(VIEWERS.keySet())) {
            Viewer viewer = VIEWERS.get(actor);
            if (viewer.session == session) {
                VIEWERS.remove(actor);
                if (actor.containerMenu == viewer.menu) {
                    actor.closeContainer();
                }
            }
        }
    }

    private static SaveResult saveItems(Session session) {
        UUID owner = session.player.getUUID();
        MinecraftServer server = session.player.level().getServer();
        try {
            CompoundTag items = captureItems(session.player);
            RealPlayerRecovery.Entry pending = RealPlayerRecovery.readPending(server, owner);
            if (pending != null && !session.id.equals(pending.session())) {
                throw new IOException("Pending inventory belongs to another session for " + owner);
            }
            if (pending != null) {
                RealPlayerRecovery.verifyUnresolved(server, owner, pending);
            }
            boolean dirty = !items.equals(session.lastSavedItems);
            try {
                CompoundTag onDisk = NbtIo.readCompressed(session.dataFile, NbtAccounter.unlimitedHeap());
                if (!session.diskSnapshot.equals(onDisk)) {
                    throw new IOException("Player data changed outside the inventory session for " + owner);
                }
            } catch (IOException | RuntimeException conflict) {
                return protect(session, pending, items, dirty, conflict, SaveResult.PROTECTED);
            }
            if (pending != null || session.hadPending) {
                pending = preserve(session, pending, items);
            }
            if (dirty) {
                CompoundTag updated = session.original.copy();
                copyItems(items, updated);
                NbtUtils.addCurrentDataVersion(updated);
                try {
                    if (pending != null) {
                        RealPlayerRecovery.beginApply(server, owner, pending);
                    }
                    RealPlayerRecovery.writePlayer(session.dataFile, owner, session.diskSnapshot, updated);
                } catch (IOException | RuntimeException conflict) {
                    return protect(session, pending, items, true, conflict, SaveResult.WRITE_PROTECTED);
                }
                session.diskSnapshot = updated;
                session.lastSavedItems = items;
                session.baseItems = itemTags(updated);
            }
            if (pending != null) {
                try {
                    RealPlayerRecovery.archive(server, owner, pending, "applied");
                    session.hadPending = false;
                } catch (IOException | RuntimeException problem) {
                    LOGGER.error("Inventory saved for {} but its pending record could not be archived", owner, problem);
                    return SaveResult.ARCHIVE_FAILED;
                }
            }
            return SaveResult.MERGED;
        } catch (IOException | RuntimeException exception) {
            LOGGER.error("Could not save or protect managed player inventory {}", owner, exception);
            return SaveResult.FAILED;
        }
    }

    private static SaveResult protect(Session session, RealPlayerRecovery.Entry pending, CompoundTag items,
                                      boolean dirty, Exception conflict, SaveResult protectedResult) throws IOException {
        if (!dirty && pending == null && !session.hadPending) {
            LOGGER.warn("{}; no unsaved inventory changes to protect", conflict.getMessage());
            return SaveResult.UNCHANGED_CONFLICT;
        }
        try {
            preserve(session, pending, items);
            return protectedResult;
        } catch (IOException | RuntimeException problem) {
            problem.addSuppressed(conflict);
            throw problem;
        }
    }

    private static RealPlayerRecovery.Entry preserve(Session session, RealPlayerRecovery.Entry pending,
                                                     CompoundTag items) throws IOException {
        RealPlayerRecovery.Entry saved = RealPlayerRecovery.preserve(session.player.level().getServer(),
                session.player.getUUID(), session.id, pending, session.baseItems, items);
        session.hadPending = true;
        return saved;
    }

    private static CompoundTag captureItems(ServerPlayer player) {
        ProblemReporter.Collector problems = new ProblemReporter.Collector(player.problemPath());
        TagValueOutput output = TagValueOutput.createWithContext(problems, player.registryAccess());
        player.saveWithoutId(output);
        if (!problems.isEmpty()) {
            throw new IllegalStateException(problems.getReport());
        }
        return itemTags(output.buildResult());
    }

    static CompoundTag itemTags(CompoundTag source) {
        CompoundTag items = new CompoundTag();
        copyItems(source, items);
        return items;
    }

    static CompoundTag upgradePlayerData(MinecraftServer server, CompoundTag saved) {
        return DataFixTypes.PLAYER.updateToCurrentVersion(server.getFixerUpper(), saved, NbtUtils.getDataVersion(saved));
    }

    static void copyItems(CompoundTag from, CompoundTag to) {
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
        private final UUID id = UUID.randomUUID();
        private final EntityPlayerMPFake player;
        private final Path dataFile;
        private final CompoundTag original;
        private CompoundTag diskSnapshot;
        private CompoundTag lastSavedItems;
        private CompoundTag baseItems;
        private boolean hadPending;
        private boolean removing;

        private Session(EntityPlayerMPFake player, Path dataFile, CompoundTag original, CompoundTag diskSnapshot,
                        CompoundTag lastSavedItems) {
            this.player = player;
            this.dataFile = dataFile;
            this.original = original;
            this.diskSnapshot = diskSnapshot;
            this.lastSavedItems = lastSavedItems;
            this.baseItems = itemTags(original);
        }
    }

    private enum SaveResult {
        MERGED,
        PROTECTED,
        UNCHANGED_CONFLICT,
        WRITE_PROTECTED,
        ARCHIVE_FAILED,
        FAILED
    }

    enum CloseResult {
        CLOSED,
        NO_SESSION,
        CONFLICT_PROTECTED,
        CONFLICT_UNCHANGED,
        WRITE_PROTECTED,
        ARCHIVE_FAILED,
        SAVE_FAILED,
        REMOVAL_FAILED
    }

    enum SpawnFailure {
        ACTIVE("That player already has an active session."),
        PENDING("That player has pending inventory changes. Ask an administrator to resolve them first."),
        MISSING_DATA("There is no saved player data for that verified profile."),
        UNREADABLE_DATA("The saved player data could not be loaded."),
        UUID_MISMATCH("The saved player data does not match that verified profile."),
        INVALID_ITEMS("The saved inventory contains data that could not be read."),
        ITEM_PREPARATION_FAILED("The saved inventory could not be prepared."),
        PLACEMENT_FAILED("The fake player could not be placed.");

        final String english;

        SpawnFailure(String english) {
            this.english = english;
        }
    }

    public static final class CheckpointInventoryException extends IOException {
        private final List<String> players;
        private final Path pendingDirectory;

        private CheckpointInventoryException(List<String> players, Path pendingDirectory) {
            super("Could not save or protect the inventory sessions for " + String.join(", ", players)
                    + ". The sessions are still active. Check the server log and writable recovery path.");
            this.players = List.copyOf(players);
            this.pendingDirectory = pendingDirectory;
        }

        public List<String> players() {
            return players;
        }

        public Path pendingDirectory() {
            return pendingDirectory;
        }
    }

    private record Viewer(Session session, AbstractContainerMenu menu) {}
}
