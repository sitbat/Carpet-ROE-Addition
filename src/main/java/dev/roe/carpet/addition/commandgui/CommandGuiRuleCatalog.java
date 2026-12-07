package dev.roe.carpet.addition.commandgui;

import carpet.CarpetServer;
import carpet.api.settings.CarpetRule;
import carpet.api.settings.RuleHelper;
import carpet.api.settings.SettingsManager;
import com.google.gson.Gson;
import java.io.BufferedReader;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.commands.Commands;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.storage.LevelResource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Serves the Command-GUI rule catalogue over its existing read-only protocol. */
public final class CommandGuiRuleCatalog {
    private static final Logger LOGGER = LoggerFactory.getLogger(CommandGuiRuleCatalog.class);
    private static final Gson JSON = new Gson();
    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z0-9_.-]+");
    private static final Pattern WHITESPACE = Pattern.compile("\\s+");
    private static final int RULES_PER_PAGE = 16;
    private static final int MAX_JSON_LENGTH = 200_000;
    private static final long QUERY_INTERVAL = TimeUnit.SECONDS.toNanos(1);
    private static final long MAX_CONFIG_BYTES = 2 * 1024 * 1024;

    private static CommandGuiRuleCatalog active;

    private final MinecraftServer server;
    private final Map<ServerPlayer, Long> lastQuery = new IdentityHashMap<>();

    private CommandGuiRuleCatalog(MinecraftServer server) {
        this.server = server;
    }

    public static void registerCodecs() {
        PayloadTypeRegistry.serverboundPlay().register(Query.TYPE, Query.CODEC);
        PayloadTypeRegistry.clientboundPlay().register(Reply.TYPE, Reply.CODEC);
    }

    public static void setEnabled(MinecraftServer server, boolean enabled) {
        if (active != null) {
            if (enabled || active.server != server) {
                return;
            }
            active = null;
            ServerPlayNetworking.unregisterGlobalReceiver(Query.TYPE.id());
        } else if (enabled) {
            var catalogue = new CommandGuiRuleCatalog(server);
            if (ServerPlayNetworking.registerGlobalReceiver(Query.TYPE, catalogue::receive)) {
                active = catalogue;
            } else {
                LOGGER.warn("Command-GUI rule catalogue channel already has a receiver");
            }
        }
    }

    public static void disconnected(ServerPlayer player) {
        if (active != null) {
            active.lastQuery.remove(player);
        }
    }

    private void receive(Query request, ServerPlayNetworking.Context context) {
        ServerPlayer player = context.player();
        if (active != this || context.server() != server || server.getPlayerList().getPlayer(player.getUUID()) != player
                || !ServerPlayNetworking.canSend(player, Reply.TYPE)) {
            return;
        }

        long now = System.nanoTime();
        Long previous = lastQuery.get(player);
        if (previous != null && now - previous < QUERY_INTERVAL) {
            return;
        }
        lastQuery.put(player, now);

        if (!Commands.LEVEL_MODERATORS.check(player.permissions())
                || !server.isDedicatedServer() && !server.getWorldData().isAllowCommands()) {
            sendError(player, request.id(), "需要开启作弊或拥有 OP 权限");
            return;
        }

        List<String> pages;
        try {
            pages = collectPages();
        } catch (RuntimeException invalidCatalogue) {
            LOGGER.warn("Could not read the Command-GUI rule catalogue", invalidCatalogue);
            sendError(player, request.id(), "无法读取 Carpet 规则目录，请查看服务端日志");
            return;
        }
        for (String page : pages) {
            ServerPlayNetworking.send(player, new Reply(request.id(), page));
        }
    }

    private List<String> collectPages() {
        var managers = new ArrayList<SettingsManager>();
        CarpetServer.forEachManager(managers::add);
        managers.sort(Comparator.comparing(SettingsManager::identifier));

        var rules = new ArrayList<Entry>();
        var defaults = new LinkedHashMap<String, String>();
        var overrides = new LinkedHashSet<String>();
        Path worldRoot = server.getWorldPath(LevelResource.ROOT);
        for (SettingsManager manager : managers) {
            String id = manager.identifier();
            if (!IDENTIFIER.matcher(id).matches()) {
                continue;
            }
            var entries = manager.getCarpetRules().stream()
                    .filter(rule -> IDENTIFIER.matcher(rule.name()).matches())
                    .sorted(Comparator.comparing(CarpetRule::name))
                    .map(rule -> describeRule(manager, rule))
                    .toList();
            rules.addAll(entries);
            try {
                Map<String, String> saved = readConfig(manager, worldRoot.resolve(id + ".conf"));
                for (Entry rule : entries) {
                    String key = id + ":" + rule.name();
                    String value = saved.get(rule.name());
                    defaults.put(key, value == null ? rule.builtinDefault() : value);
                    if (value != null) {
                        overrides.add(key);
                    }
                }
            } catch (IOException unavailable) {
                LOGGER.warn("Could not read saved Carpet settings for {}", id, unavailable);
            }
        }

        var pages = new ArrayList<String>();
        int start = 0;
        do {
            int end = Math.min(start + RULES_PER_PAGE, rules.size());
            boolean last = end == rules.size();
            String json = JSON.toJson(new Page(pages.size(), last, "", rules.subList(start, end),
                    last ? defaults : null, last ? overrides : null));
            if (json.length() > MAX_JSON_LENGTH) {
                throw new IllegalArgumentException("Carpet rule catalogue page exceeds the Command-GUI packet limit");
            }
            pages.add(json);
            start = end;
        } while (start < rules.size());
        return pages;
    }

    private static Entry describeRule(SettingsManager manager, CarpetRule<?> rule) {
        List<String> categories = List.copyOf(rule.categories());
        return new Entry(manager.identifier(), rule.name(), RuleHelper.translatedName(rule),
                RuleHelper.translatedDescription(rule), categories,
                categories.stream().map(category -> RuleHelper.translatedCategory(manager.identifier(), category)).toList(),
                List.copyOf(rule.suggestions()), RuleHelper.toRuleString(rule.value()),
                RuleHelper.toRuleString(rule.defaultValue()), rule.type().getSimpleName(), rule.strict(), manager.locked());
    }

    private static Map<String, String> readConfig(SettingsManager manager, Path path) throws IOException {
        var saved = new HashMap<String, String>();
        try {
            if (Files.size(path) > MAX_CONFIG_BYTES) {
                throw new IOException("Carpet settings file exceeds the catalogue read limit");
            }
            try (BufferedReader file = Files.newBufferedReader(path)) {
                String line;
                while ((line = file.readLine()) != null) {
                    String[] fields = WHITESPACE.split(line, 2);
                    if (fields.length == 2 && !fields[1].startsWith("#") && manager.getCarpetRule(fields[0]) != null) {
                        saved.put(fields[0], fields[1].strip());
                    }
                }
            }
        } catch (NoSuchFileException missing) {
            return Map.of();
        }
        return saved;
    }

    private static void sendError(ServerPlayer player, int request, String message) {
        var page = new Page(0, true, message, List.of(), null, null);
        ServerPlayNetworking.send(player, new Reply(request, JSON.toJson(page)));
    }

    // Component names in these records form the JSON schema used by released Command-GUI clients.
    private record Entry(String manager, String name, String title, String description, List<String> categories,
                         List<String> categoryLabels, List<String> options, String value, String builtinDefault,
                         String type, boolean strict, boolean locked) {}

    private record Page(int index, boolean last, String error, List<Entry> rules,
                        Map<String, String> defaults, Set<String> overrides) {}

    private record Query(int id) implements CustomPacketPayload {
        private static final Type<Query> TYPE = new Type<>(Identifier.fromNamespaceAndPath("command-gui", "rules-query"));
        private static final StreamCodec<RegistryFriendlyByteBuf, Query> CODEC = StreamCodec.of(
                (buf, query) -> buf.writeVarInt(query.id), buf -> new Query(buf.readVarInt()));

        @Override
        public Type<Query> type() {
            return TYPE;
        }
    }

    private record Reply(int id, String json) implements CustomPacketPayload {
        private static final Type<Reply> TYPE = new Type<>(Identifier.fromNamespaceAndPath("command-gui", "rules-snapshot"));
        private static final StreamCodec<RegistryFriendlyByteBuf, Reply> CODEC = StreamCodec.of((buf, reply) -> {
            buf.writeVarInt(reply.id);
            buf.writeUtf(reply.json, MAX_JSON_LENGTH);
        }, buf -> new Reply(buf.readVarInt(), buf.readUtf(MAX_JSON_LENGTH)));

        @Override
        public Type<Reply> type() {
            return TYPE;
        }
    }
}
