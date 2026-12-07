package dev.roe.carpet.addition.commandgui;

import carpet.api.settings.CarpetRule;
import carpet.api.settings.Validator;
import carpet.patches.EntityPlayerMPFake;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.logging.LogUtils;
import dev.roe.carpet.addition.CarpetRoeSettings;
import dev.roe.carpet.addition.checkpoint.storage.inventory.InventoryRosterCompatibility;
import dev.roe.carpet.addition.commandgui.inventory.CommandGuiInventory;
import dev.roe.carpet.addition.commandgui.inventory.InventoryPolicy;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import org.slf4j.Logger;

/** Service lifetime and packet ownership are independent of the world roster's lifetime. */
public final class CommandGuiFeatures {
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final boolean NETWORKING = FabricLoader.getInstance().isModLoaded("fabric-networking-api-v1");
    private static final boolean OLD_CATALOG = FabricLoader.getInstance().isModLoaded("command-gui");
    private static final int MAX_SUPPLY_QUEUE = 16;
    private static final long SUPPLY_INTERVAL = TimeUnit.MILLISECONDS.toNanos(250);
    private static CommandGuiFeatures active;

    private final MinecraftServer server;
    private final InventoryPolicy policy;
    private final Map<UUID, SupplyQueue> supply = new HashMap<>();
    private CommandGuiInventory index;
    private boolean inventoryRequested;
    private boolean catalogueRequested;

    private CommandGuiFeatures(MinecraftServer server) {
        this.server = server;
        policy = InventoryRosterCompatibility.embeddedOwner() ? InventoryPolicy.attach(server) : null;
    }

    public static void initialize() {
        if (!NETWORKING) {
            return;
        }
        if (InventoryRosterCompatibility.embeddedOwner()) {
            CommandGuiInventoryNetwork.registerCodecs();
        }
        if (!OLD_CATALOG) {
            CommandGuiRuleCatalog.registerCodecs();
        }
        if (InventoryRosterCompatibility.embeddedOwner() || !OLD_CATALOG) {
            CommandGuiInventoryNetwork.registerDisconnectHook();
        }
    }

    public static void registerCommands(CommandDispatcher<CommandSourceStack> dispatcher) {
        if (NETWORKING && InventoryRosterCompatibility.embeddedOwner()) {
            InventoryPolicy.register(dispatcher, CommandGuiFeatures::activePolicy, CommandGuiFeatures::policyChanged,
                    CommandGuiFeatures::inventoryStatus);
        }
    }

    public static void start(MinecraftServer server) {
        if (!server.isDedicatedServer()) {
            return;
        }
        active = new CommandGuiFeatures(server);
        active.updateRules();
    }

    public static void rulesChanged(MinecraftServer server) {
        var services = forServer(server);
        if (services != null) {
            services.updateRules();
        }
    }

    public static void tick(MinecraftServer server) {
        var services = forServer(server);
        if (services == null || services.index == null) {
            return;
        }
        services.policy.tick();
        services.index.tick();
        services.tickSupply();
    }

    public static void playerJoined(ServerPlayer player) {
        var services = forServer(player.level().getServer());
        // Fake login can precede the /realplayer handoff. Observe fakes after that transaction settles.
        if (services != null && services.index != null && !(player instanceof EntityPlayerMPFake)) {
            services.policy.observe(player);
        }
    }

    public static void stop(MinecraftServer server) {
        var services = forServer(server);
        if (services == null) {
            return;
        }
        active = null;
        services.disableInventory(false);
        if (services.catalogueRequested) {
            CommandGuiRuleCatalog.setEnabled(server, false);
        }
        if (services.policy != null) {
            services.policy.close();
        }
    }

    private void updateRules() {
        boolean inventory = NETWORKING && policy != null && CarpetRoeSettings.commandGuiInventorySync;
        if (inventory != inventoryRequested) {
            inventoryRequested = inventory;
            if (inventory) {
                enableInventory();
            } else {
                disableInventory(true);
            }
        }
        boolean catalogue = NETWORKING && !OLD_CATALOG && CarpetRoeSettings.commandGuiRuleCatalog;
        if (catalogue != catalogueRequested) {
            catalogueRequested = catalogue;
            CommandGuiRuleCatalog.setEnabled(server, catalogue);
        }
    }

    private void enableInventory() {
        if (!policy.activate()) {
            LOGGER.error("Command-GUI inventory could not be enabled. Check its configuration and roster.");
            return;
        }
        try {
            var prepared = new CommandGuiInventory(server, policy, CommandGuiInventoryNetwork.INVENTORY_SENDER);
            if (!CommandGuiInventoryNetwork.enable()) {
                prepared.close();
                policy.deactivate();
                LOGGER.error("Command-GUI inventory channels are already registered by another service.");
                return;
            }
            index = prepared;
        } catch (RuntimeException error) {
            CommandGuiInventoryNetwork.disable();
            policy.deactivate();
            LOGGER.error("Could not start Command-GUI inventory synchronization.", error);
            return;
        }
        broadcastBlacklist();
    }

    private void disableInventory(boolean notify) {
        if (index == null) {
            return;
        }
        CommandGuiInventory closed = index;
        index = null;
        supply.clear();
        if (notify) {
            for (var viewer : server.getPlayerList().getPlayers()) {
                CommandGuiInventoryNetwork.sendBlacklist(viewer, false, List.of());
            }
        }
        CommandGuiInventoryNetwork.disable();
        closed.close();
        policy.deactivate();
    }

    static void disconnected(MinecraftServer server, ServerPlayer player) {
        var services = forServer(server);
        if (services == null) {
            return;
        }
        if (services.catalogueRequested) {
            CommandGuiRuleCatalog.disconnected(player);
        }
        if (services.index != null) {
            services.index.disconnect(player);
            var queue = services.supply.get(player.getUUID());
            if (queue != null && queue.viewer == player) {
                services.supply.remove(player.getUUID());
            }
        }
    }

    static void inventoryRequest(MinecraftServer server, ServerPlayer player, String message) {
        var services = forServer(server);
        if (services != null && services.index != null && current(server, player)) {
            services.index.request(player, message);
        }
    }

    static void supplyRequest(MinecraftServer server, ServerPlayer player, InventoryPolicy.SupplyRequest request) {
        var services = forServer(server);
        if (services == null || services.index == null || !current(server, player)
                || !CommandGuiInventoryNetwork.acceptsSupplyResults(player)) {
            return;
        }
        var queue = services.supply.get(player.getUUID());
        if (queue == null || queue.viewer != player) {
            queue = new SupplyQueue(player);
            services.supply.put(player.getUUID(), queue);
        }
        if (queue.requests.size() < MAX_SUPPLY_QUEUE) {
            queue.requests.addLast(request);
        }
    }

    private void tickSupply() {
        long now = System.nanoTime();
        var iterator = supply.values().iterator();
        while (iterator.hasNext()) {
            var queue = iterator.next();
            if (!current(server, queue.viewer) || !CommandGuiInventoryNetwork.acceptsSupplyResults(queue.viewer)) {
                iterator.remove();
                continue;
            }
            if (queue.started && now - queue.lastStarted < SUPPLY_INTERVAL) {
                continue;
            }
            var request = queue.requests.pollFirst();
            if (request == null) {
                iterator.remove();
                continue;
            }
            queue.started = true;
            queue.lastStarted = now;
            var result = policy.handleSupply(queue.viewer, request);
            CommandGuiInventoryNetwork.sendSupplyResult(queue.viewer, request.request(), result);
        }
    }

    private static final class SupplyQueue {
        private final ServerPlayer viewer;
        private final ArrayDeque<InventoryPolicy.SupplyRequest> requests = new ArrayDeque<>();
        private boolean started;
        private long lastStarted;

        private SupplyQueue(ServerPlayer viewer) {
            this.viewer = viewer;
        }
    }

    static void sendBlacklist(ServerPlayer player) {
        var services = forServer(player.level().getServer());
        if (services != null && services.index != null && current(services.server, player)) {
            services.sendViewerBlacklist(player);
        }
    }

    private void sendViewerBlacklist(ServerPlayer player) {
        boolean allowed = policy.canView(player) && policy.blacklistReady();
        var names = allowed ? policy.blacklistedNames().stream().sorted().toList() : List.<String>of();
        CommandGuiInventoryNetwork.sendBlacklist(player, allowed, names);
    }

    private void broadcastBlacklist() {
        for (var player : server.getPlayerList().getPlayers()) {
            sendViewerBlacklist(player);
        }
    }

    private static void policyChanged(MinecraftServer server) {
        var services = forServer(server);
        if (services != null && services.index != null) {
            services.index.invalidate();
            services.broadcastBlacklist();
        }
    }

    private static Component inventoryStatus(MinecraftServer server) {
        var services = forServer(server);
        return services != null && services.index != null
                ? Component.literal("Command-GUI inventory: " + services.index.metrics()) : Component.literal("Command-GUI inventory service is disabled.");
    }

    private static InventoryPolicy activePolicy(MinecraftServer server) {
        var services = forServer(server);
        return services != null && services.index != null ? services.policy : null;
    }

    private static CommandGuiFeatures forServer(MinecraftServer server) {
        return active != null && active.server == server ? active : null;
    }

    private static boolean current(MinecraftServer server, ServerPlayer player) {
        return server.getPlayerList().getPlayer(player.getUUID()) == player;
    }

    public static final class InventoryRule extends Validator<Boolean> {
        @Override
        public Boolean validate(CommandSourceStack source, CarpetRule<Boolean> rule, Boolean value, String input) {
            return validateOwner(source, value, !InventoryRosterCompatibility.embeddedOwner(),
                    "command-gui-inventory-sync");
        }
    }

    public static final class CatalogueRule extends Validator<Boolean> {
        @Override
        public Boolean validate(CommandSourceStack source, CarpetRule<Boolean> rule, Boolean value, String input) {
            return validateOwner(source, value, OLD_CATALOG, "command-gui");
        }
    }

    private static Boolean validateOwner(CommandSourceStack source, Boolean value, boolean external, String mod) {
        if (!value) {
            return false;
        }
        String failure = external ? "Command-GUI is provided by the installed " + mod + " JAR."
                : !NETWORKING ? "This rule requires Fabric API networking for Minecraft 26.3." : null;
        if (failure == null) {
            return true;
        }
        if (source == null) {
            LOGGER.warn(failure);
        } else {
            source.sendFailure(Component.literal(failure));
        }
        return null;
    }
}
