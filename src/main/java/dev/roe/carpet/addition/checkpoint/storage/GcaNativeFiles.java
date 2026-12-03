package dev.roe.carpet.addition.checkpoint.storage;

import carpet.patches.EntityPlayerMPFake;
import com.google.gson.Gson;
import com.mojang.serialization.Codec;
import com.mojang.serialization.JsonOps;
import dev.roe.carpet.addition.realplayer.RealPlayerSessions;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

/** GCA's own schemas, tied to one world and to the roster from the same checkpoint. */
public final class GcaNativeFiles {
    private static final String GCA = "dev.dubhe.gugle.carpet.";
    private static final List<String> NAMES = List.of("blist", "bot", "bot_group", "controller",
            "location", "todo", "welcome", "wlist");
    private static final Set<String> REGISTRY = Set.copyOf(NAMES);
    private static final Set<String> STATIC_FILES = NAMES.stream().map(name -> name + ".json")
            .collect(Collectors.toUnmodifiableSet());
    private static final String RESIDENTS = "residents.json";
    private static final int MAX_ENTRIES = 4096;
    private static final int MAX_RESIDENTS = 512;

    private GcaNativeFiles() {}

    public interface ConfigOwner {
        void roe$verifyConfigOwner(MinecraftServer server, String filename) throws IOException;
        byte[] roe$freezeConfig(MinecraftServer server, String filename, int maxEntries, int maxBytes) throws IOException;
    }

    static boolean tracks(String filename) {
        return RESIDENTS.equals(filename) || STATIC_FILES.contains(filename);
    }

    static void capture(MinecraftServer server, Set<UUID> checkpointActors, boolean checkpoint,
                        long deadline, Map<Path, byte[]> files) throws IOException {
        try {
            var access = Bindings.INSTANCE;
            requireNoPendingSpawn(access);
            if (!(access.configs.get(null) instanceof Map<?, ?> nativeConfigs)
                    || !nativeConfigs.keySet().equals(REGISTRY)) {
                throw new IOException("Unexpected GCA world configuration registry");
            }
            for (String name : NAMES) {
                GcaAmsOwners.requireDeadline(deadline);
                String filename = name + ".json";
                var config = requireOwner(nativeConfigs.get(name), filename);
                files.put(GcaAmsOwners.GCA_DIRECTORY.resolve(filename),
                        config.roe$freezeConfig(server, filename, MAX_ENTRIES, GcaAmsOwners.MAX_FILE_BYTES));
            }
            byte[] residents = residents(access, server, checkpointActors, checkpoint, deadline);
            files.put(GcaAmsOwners.GCA_DIRECTORY.resolve(RESIDENTS), residents);
            requireNoPendingSpawn(access);
        } catch (ReflectiveOperationException | LinkageError | RuntimeException error) {
            throw new IOException("Could not capture the pinned GCA native file owners", error);
        }
    }

    private static void requireNoPendingSpawn(Bindings access) throws IllegalAccessException, IOException {
        if (!(access.pendingSpawns.get(null) instanceof Set<?> spawns) || !spawns.isEmpty()) {
            throw new IOException("A GCA fake player login is pending");
        }
    }

    private static byte[] residents(Bindings access, MinecraftServer server, Set<UUID> checkpointActors,
                                    boolean checkpoint, long deadline) throws IOException, ReflectiveOperationException {
        var residentManager = access.residentManager.invoke(server);
        if (residentManager == null) {
            throw new IOException("GCA native resident manager is unavailable");
        }
        var config = requireOwner(access.residentConfig.get(residentManager), RESIDENTS);
        config.roe$verifyConfigOwner(server, RESIDENTS);
        if (!access.residency.getBoolean(null)) {
            if (checkpoint && !checkpointActors.isEmpty()) {
                throw new IOException("GCA residency is disabled for checkpoint actors");
            }
            return config.roe$freezeConfig(server, RESIDENTS, MAX_ENTRIES, GcaAmsOwners.MAX_FILE_BYTES);
        }
        var rows = new LinkedHashMap<String, Object>();
        var ids = new HashSet<UUID>();
        boolean reloadAction = access.reloadAction.getBoolean(null);
        for (var player : server.getPlayerList().getPlayers()) {
            if (!(player instanceof EntityPlayerMPFake) || RealPlayerSessions.isManaged(player)) {
                continue;
            }
            GcaAmsOwners.requireDeadline(deadline);
            if (rows.size() >= MAX_RESIDENTS) {
                throw new IOException("GCA resident count exceeds the capture budget");
            }
            Object row = access.createBotInfo.invoke(null, player, "Resident bot", reloadAction);
            String name = (String) access.rowName.invoke(row);
            if (rows.putIfAbsent(name, row) != null || !ids.add(player.getUUID())) {
                throw new IOException("Duplicate GCA resident identity at the cut");
            }
        }
        if (checkpoint && !ids.equals(checkpointActors)) {
            throw new IOException("GCA resident identities differ from the checkpoint actors");
        }
        var tree = access.residentCodec.encodeStart(JsonOps.INSTANCE, rows).result()
                .orElseThrow(() -> new IOException("GCA native resident codec rejected the roster"));
        byte[] bytes = access.gson.toJson(tree).getBytes(StandardCharsets.UTF_8);
        if (bytes.length > GcaAmsOwners.MAX_FILE_BYTES) {
            throw new IOException("GCA resident bytes exceed the capture budget");
        }
        config.roe$verifyConfigOwner(server, RESIDENTS);
        return bytes;
    }

    private static ConfigOwner requireOwner(Object candidate, String filename) throws IOException {
        if (!(candidate instanceof ConfigOwner owner)) {
            throw new IOException("No GCA native config owner for " + filename);
        }
        return owner;
    }

    private static final class Bindings {
        private static final Bindings INSTANCE = open();
        private final Gson gson;
        private final Field configs;
        private final Field pendingSpawns;
        private final Field residentConfig;
        private final Field residency;
        private final Field reloadAction;
        private final Method residentManager;
        private final Method createBotInfo;
        private final Method rowName;
        private final Codec<Map<String, Object>> residentCodec;

        @SuppressWarnings("unchecked")
        private Bindings() throws ReflectiveOperationException {
            Class<?> config = Class.forName(GCA + "config.GcaConfig");
            gson = (Gson) config.getField("GSON").get(null);
            configs = config.getField("CONFIGS");
            pendingSpawns = field(Class.forName(GCA + "util.BotSpawnUtil"), "SpawningBots");
            residentManager = Class.forName(GCA + "api.inject.IFakeResident").getMethod("getGCAResident");
            residentConfig = field(Class.forName(GCA + "tools.player.FakePlayerResident"), "config");
            Class<?> settings = Class.forName(GCA + "GcaSetting");
            residency = settings.getField("fakePlayerResident");
            reloadAction = settings.getField("fakePlayerReloadAction");
            Class<?> info = Class.forName(GCA + "entry.BotInfo");
            createBotInfo = info.getMethod("create", ServerPlayer.class, String.class, boolean.class);
            rowName = info.getMethod("name");
            residentCodec = Codec.unboundedMap(Codec.STRING, (Codec<Object>) info.getField("CODEC").get(null));
        }

        private static Field field(Class<?> owner, String name) throws ReflectiveOperationException {
            var field = owner.getDeclaredField(name);
            if (!field.trySetAccessible()) {
                throw new IllegalAccessException(name);
            }
            return field;
        }

        private static Bindings open() {
            try {
                return new Bindings();
            } catch (ReflectiveOperationException error) {
                throw new ExceptionInInitializerError(error);
            }
        }
    }
}
