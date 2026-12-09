package dev.roe.carpet.addition.commandgui.inventory;

import carpet.patches.EntityPlayerMPFake;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.logging.LogUtils;
import dev.roe.carpet.addition.checkpoint.storage.inventory.InventoryRosterCut;
import dev.roe.carpet.addition.realplayer.RealPlayerSessions;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.regex.Pattern;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.players.NameAndId;
import net.minecraft.world.level.storage.LevelResource;
import org.slf4j.Logger;

/** Server-thread owner of Command-GUI's access policy and durable fake-player identity attestations. */
public final class InventoryPolicy {
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final Pattern GAME_ID = Pattern.compile("[A-Za-z0-9_]{1,16}");
    private static final int ROSTER_FLUSH_INTERVAL = 100;

    public record Timing(int mergeTicks, int fingerprintTicks, int offlineScanSeconds,
                         int consistencySeconds, int offlineApplyPerTick) {}

    public record SupplyRequest(UUID request, UUID holder, String name, int action, String dimension,
                                double x, double y, double z) {}

    public record SupplyResult(int outcome, String reason) {}

    private final MinecraftServer server;
    private final Path configFile;
    private final Path blacklistFile;
    private final Path rosterFile;
    private final Path temporaryRoster;
    private final Map<UUID, String> bots = new HashMap<>();
    private final Set<UUID> realAccounts = new HashSet<>();

    private InventoryPolicyFiles.Config config = InventoryPolicyFiles.Config.defaults(false);
    private Map<UUID, String> botSnapshot;
    private Set<String> blacklist = Set.of();
    private boolean active;
    private boolean rosterReady;
    private boolean rosterDirty;
    private boolean configReady;
    private boolean blacklistReady;
    private int flushDelay;

    private InventoryPolicy(MinecraftServer server) {
        this.server = server;
        Path configDir = FabricLoader.getInstance().getConfigDir();
        configFile = configDir.resolve("command-gui-inventory-sync.json");
        blacklistFile = configDir.resolve("command-gui-inventory-sync-supply-blacklist.json");
        Path world = server.getWorldPath(LevelResource.ROOT);
        rosterFile = world.resolve(InventoryRosterCut.FILE);
        temporaryRoster = world.resolve(InventoryRosterCut.TEMP_FILE);
    }

    public static InventoryPolicy attach(MinecraftServer server) {
        var policy = new InventoryPolicy(server);
        InventoryRosterCut.bind(server, () -> policy.rosterDirty);
        policy.loadRoster();
        InventoryRosterCut.ready(server);
        return policy;
    }

    public boolean activate() {
        if (active) {
            return true;
        }
        if (!rosterReady) {
            loadRoster();
            if (!rosterReady) {
                return false;
            }
        }
        active = true;
        reload();
        return true;
    }

    public void deactivate() {
        active = false;
        flushRoster();
    }

    public void close() {
        deactivate();
        InventoryRosterCut.stop(server);
    }

    public boolean isActive() {
        return active;
    }

    public void tick() {
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            observe(player);
        }
        if (rosterDirty && --flushDelay <= 0) {
            flushRoster();
        }
    }

    public boolean canView(ServerPlayer player) {
        return active && server.getPlayerList().getPlayer(player.getUUID()) == player
                && (config.allowNonOp() || config.viewers().contains(player.getUUID()) || isOperator(player));
    }

    public boolean isTrustedFake(ServerPlayer player) {
        return player instanceof EntityPlayerMPFake && !RealPlayerSessions.isManaged(player)
                && !realAccounts.contains(player.getUUID()) && validName(player.getGameProfile().name());
    }

    public void observe(ServerPlayer player) {
        if (!active || player.level().getServer() != server) {
            return;
        }
        UUID id = player.getUUID();
        if (isTrustedFake(player)) {
            String name = player.getGameProfile().name();
            if (!Objects.equals(bots.put(id, name), name)) {
                rosterChanged();
            }
        } else if (!(player instanceof EntityPlayerMPFake) || RealPlayerSessions.isManaged(player)) {
            boolean newReal = realAccounts.add(id);
            if (bots.remove(id) != null || newReal) {
                rosterChanged();
            }
        }
    }

    public Map<UUID, String> trustedBots() {
        if (botSnapshot == null) {
            // Legacy roster spellings are preserved on disk. Only names the current protocol accepts are usable.
            var trusted = new HashMap<UUID, String>();
            bots.forEach((id, name) -> {
                if (validName(name)) {
                    trusted.put(id, name);
                }
            });
            botSnapshot = Map.copyOf(trusted);
        }
        return botSnapshot;
    }

    public String trustedName(UUID id) {
        String name = bots.get(id);
        if (!validName(name) || realAccounts.contains(id)) {
            return null;
        }
        ServerPlayer present = server.getPlayerList().getPlayer(id);
        return present == null || isTrustedFake(present) && name.equals(present.getGameProfile().name()) ? name : null;
    }

    public Timing timing() {
        return config.timing();
    }

    public boolean blacklistReady() {
        return active && blacklistReady;
    }

    public Set<String> blacklistedNames() {
        return blacklist;
    }

    public SupplyResult handleSupply(ServerPlayer player, SupplyRequest request) {
        return InventorySupplyActions.execute(server, this, player, request);
    }

    public static void register(CommandDispatcher<CommandSourceStack> dispatcher,
                                Function<MinecraftServer, InventoryPolicy> activePolicy,
                                Consumer<MinecraftServer> changed, Function<MinecraftServer, Component> status) {
        InventoryPolicyCommands.register(dispatcher, activePolicy, changed, status);
    }

    static boolean validName(String name) {
        return name != null && GAME_ID.matcher(name).matches();
    }

    static boolean isOperator(ServerPlayer player) {
        return player.level().getServer().getPlayerList().isOp(new NameAndId(player.getGameProfile()));
    }

    boolean reload() {
        try {
            config = InventoryPolicyFiles.loadConfig(configFile);
            configReady = true;
            InventoryRosterCut.configWriteSucceeded(server);
        } catch (IOException | RuntimeException error) {
            config = InventoryPolicyFiles.Config.defaults(false);
            configReady = false;
            LOGGER.warn("Command-GUI inventory configuration is unavailable; viewing is restricted to operators", error);
        }
        try {
            blacklist = InventoryPolicyFiles.loadBlacklist(blacklistFile);
            blacklistReady = true;
        } catch (IOException | RuntimeException error) {
            blacklistReady = false;
            LOGGER.warn("Command-GUI supply blacklist is unavailable; typed recalls are disabled", error);
        }
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            observe(player);
        }
        config.imports().forEach((id, name) -> {
            ServerPlayer present = server.getPlayerList().getPlayer(id);
            if (present != null || realAccounts.contains(id)) {
                return;
            }
            if (!Objects.equals(bots.put(id, name), name)) {
                rosterChanged();
            }
        });
        return flushRoster() && configReady && blacklistReady;
    }

    void trust(UUID id, String name) throws IOException {
        requireEditableConfig();
        if (!validName(name)) {
            throw new IOException("Invalid game ID");
        }
        ServerPlayer present = server.getPlayerList().getPlayer(id);
        if (realAccounts.contains(id) || present != null && !isTrustedFake(present)) {
            throw new IOException("The UUID belongs to a real or managed player");
        }
        if (present != null && !name.equals(present.getGameProfile().name())) {
            throw new IOException("The game ID differs from the loaded fake profile");
        }
        if (trustedBots().entrySet().stream()
                .anyMatch(entry -> !id.equals(entry.getKey()) && name.equalsIgnoreCase(entry.getValue()))) {
            throw new IOException("Another trusted UUID already owns this game ID");
        }
        var imports = new HashMap<>(config.imports());
        imports.put(id, name);
        writeConfig(config.withImports(imports));
        if (!Objects.equals(bots.put(id, name), name)) {
            rosterChanged();
        }
        requireRosterFlush();
    }

    void untrust(UUID id) throws IOException {
        requireEditableConfig();
        var imports = new HashMap<>(config.imports());
        if (imports.remove(id) != null) {
            writeConfig(config.withImports(imports));
        }
        if (bots.remove(id) != null) {
            rosterChanged();
        }
        requireRosterFlush();
    }

    boolean changeBlacklist(String name, boolean add) throws IOException {
        if (!blacklistReady()) {
            throw new IOException("Supply blacklist is unavailable; correct the file and reload first");
        }
        if (!validName(name)) {
            throw new IOException("Game ID must contain 1–16 letters, digits or underscores");
        }
        Set<String> changed = new HashSet<>(blacklist);
        if (!(add ? changed.add(name) : changed.remove(name))) {
            return false;
        }
        InventoryPolicyFiles.writeBlacklist(blacklistFile, changed);
        blacklist = Set.copyOf(changed);
        return true;
    }

    private void requireEditableConfig() throws IOException {
        if (!active || !configReady) {
            throw new IOException("Inventory configuration is unavailable; correct the file and reload first");
        }
    }

    private void writeConfig(InventoryPolicyFiles.Config next) throws IOException {
        try {
            InventoryPolicyFiles.writeConfig(configFile, next);
        } catch (IOException | RuntimeException error) {
            InventoryRosterCut.configWriteFailed(server);
            throw error;
        }
        config = next;
        InventoryRosterCut.configWriteSucceeded(server);
    }

    private void loadRoster() {
        var attempt = InventoryRosterCut.begin(server, rosterFile, true);
        try {
            if (!InventoryPolicyFiles.absent(rosterFile.getParent())
                    && !Files.isDirectory(rosterFile.getParent(), LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("Inventory roster folder is not a regular directory");
            }
            if (!InventoryPolicyFiles.absent(temporaryRoster)) {
                throw new IOException("An unpublished inventory roster temporary file exists");
            }
            if (InventoryPolicyFiles.absent(rosterFile)) {
                InventoryRosterCut.provedMissing(rosterFile);
            } else {
                String json = InventoryPolicyFiles.read(rosterFile, InventoryPolicyFiles.MAX_ROSTER_BYTES);
                var roster = InventoryPolicyFiles.readRoster(json);
                bots.putAll(roster.bots());
                realAccounts.addAll(roster.realAccounts());
                InventoryRosterCut.observedRead(rosterFile, json);
            }
            rosterReady = true;
        } catch (IOException | RuntimeException error) {
            LOGGER.warn("Command-GUI world roster is unavailable; embedded inventory sync will remain disabled", error);
        } finally {
            InventoryRosterCut.finish(attempt, rosterReady);
        }
    }

    private void rosterChanged() {
        botSnapshot = null;
        if (!rosterDirty) {
            rosterDirty = true;
            flushDelay = ROSTER_FLUSH_INTERVAL;
        }
    }

    private void requireRosterFlush() throws IOException {
        if (!flushRoster()) {
            throw new IOException("The world roster could not be committed; it will be retried");
        }
    }

    private boolean flushRoster() {
        if (!rosterDirty) {
            return true;
        }
        flushDelay = ROSTER_FLUSH_INTERVAL;
        var attempt = InventoryRosterCut.begin(server, rosterFile, false);
        try {
            String text = InventoryPolicyFiles.rosterJson(bots, realAccounts);
            byte[] bytes = InventoryPolicyFiles.limitUtf8(text, InventoryPolicyFiles.MAX_ROSTER_BYTES);
            InventoryPolicyFiles.ensureDirectory(rosterFile.getParent());
            Files.write(temporaryRoster, bytes, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                    StandardOpenOption.TRUNCATE_EXISTING, LinkOption.NOFOLLOW_LINKS);
            InventoryRosterCut.observedWrite(temporaryRoster, text);
            InventoryPolicyFiles.moveIntoPlace(temporaryRoster, rosterFile);
            InventoryRosterCut.published(temporaryRoster, rosterFile);
            rosterDirty = false;
        } catch (IOException | RuntimeException error) {
            LOGGER.warn("Command-GUI world roster could not be committed", error);
        } finally {
            InventoryRosterCut.finish(attempt, !rosterDirty);
        }
        return !rosterDirty;
    }
}
