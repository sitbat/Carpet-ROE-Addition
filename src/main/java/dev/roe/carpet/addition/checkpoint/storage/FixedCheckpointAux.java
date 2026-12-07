package dev.roe.carpet.addition.checkpoint.storage;

import com.google.gson.JsonElement;
import dev.roe.carpet.addition.checkpoint.CheckpointSaveBatch;
import dev.roe.carpet.addition.checkpoint.storage.inventory.InventoryRosterCompatibility;
import dev.roe.carpet.addition.checkpoint.storage.inventory.InventoryRosterCut;
import dev.roe.carpet.addition.realplayer.RealPlayerSessions;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import net.minecraft.core.BlockPos;
import net.minecraft.core.UUIDUtil;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.nbt.Tag;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.PlayerAdvancements;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.stats.ServerStatsCounter;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.level.LevelReader;
import net.minecraft.world.level.border.WorldBorder;
import net.minecraft.world.level.saveddata.SavedData;
import net.minecraft.world.level.saveddata.SavedDataType;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.level.storage.SavedDataStorage;
import net.minecraft.world.level.storage.TagValueOutput;
import net.minecraft.world.scores.ScoreboardSaveData;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** The Minecraft 26.3 owners of level.dat, SavedData, and player files. */
public final class FixedCheckpointAux {
    private static final Logger LOGGER = LoggerFactory.getLogger("Carpet ROE SavedData");
    private static final String SAVED_DATA_THREAD_FAILURE = "auxiliary SavedData access outside simulation thread";
    private static final int MAX_DIAGNOSTIC_FRAMES = 24;
    private static final boolean ENABLED = Boolean.getBoolean("carpet.roe.checkpoint.fixedC2meAux");
    private static final long MAX_FILE_BYTES = 1L << 20;
    private static final long MAX_CAPTURE_BYTES = 16L << 20;
    private static final long MAX_RETAINED_BYTES = 64L << 20;
    private static final int MAX_CAPTURE_ENTRIES = 2048;
    private static final int MAX_JOURNAL_ENTRIES = 2048;
    private static final int MAX_PLAYERS = 64;
    private static final String ATTACHMENTS = "fabric:attachments";
    private static volatile FixedCheckpointAux active;

    private final MinecraftServer server;
    private final Path root;
    private final boolean customNameAvailable;
    private final boolean inventoryRosterAvailable;
    private final Map<Path, Payload> playerFiles = new HashMap<>();
    private final AtomicBoolean savedDataThreadViolation = new AtomicBoolean();
    private long journalRetainedBytes;
    private long journalNbtBytes;
    private volatile String blocker;

    private FixedCheckpointAux(MinecraftServer server) {
        this.server = server;
        root = absolute(server.getWorldPath(LevelResource.ROOT));
        customNameAvailable = FixedCustomNameData.available();
        inventoryRosterAvailable = InventoryRosterCompatibility.embeddedOwner() || InventoryRosterCompatibility.supported();
    }

    public interface StorageAccess {
        Path roe$fixedDataFolder();

        Map<SavedDataType<?>, Optional<SavedData>> roe$fixedDataCache();

        boolean roe$fixedReadFailed();

        WorldBorder roe$worldgenSpawnBorder();

        void roe$trackWorldgenSpawnBorder(WorldBorder border);
    }

    public interface SpawnBorderAccess {
        WorldBorder roe$spawnBoundsView();

        void roe$trackSpawnBounds(FixedCheckpointAux aux);
    }

    public static FixedCheckpointAux forServer(MinecraftServer server) {
        var aux = active;
        return aux != null && aux.server == server ? aux : null;
    }

    public static WorldBorder worldgenSpawnBorder(LevelReader reader) {
        if (!(reader instanceof WorldGenRegion region)) {
            return null;
        }
        var level = region.getLevel();
        var server = level.getServer();
        if (forServer(server) == null || server.isSameThread()) {
            return null;
        }
        return ((StorageAccess) level.getDataStorage()).roe$worldgenSpawnBorder();
    }

    /** This view is passed only to the native spawn-position bounds tests. */
    public static final class SpawnBorderView extends WorldBorder {
        private final FixedCheckpointAux owner;
        private volatile SpawnBounds bounds;

        public SpawnBorderView(FixedCheckpointAux owner, WorldBorder border) {
            this.owner = owner;
            publish(border);
        }

        public void publish(WorldBorder border) {
            if (!owner.server.isSameThread()) {
                owner.recordSavedDataThreadViolation(WorldBorder.TYPE, "update world border");
                return;
            }
            double minX = border.getMinX();
            double minZ = border.getMinZ();
            double maxX = border.getMaxX();
            double maxZ = border.getMaxZ();
            var previous = bounds;
            if (previous == null || previous.minX != minX || previous.minZ != minZ
                    || previous.maxX != maxX || previous.maxZ != maxZ) {
                bounds = new SpawnBounds(minX, minZ, maxX, maxZ);
            }
        }

        @Override
        public boolean isWithinBounds(BlockPos position) {
            var current = bounds;
            return position.getX() >= current.minX && position.getX() < current.maxX
                    && position.getZ() >= current.minZ && position.getZ() < current.maxZ;
        }

        private record SpawnBounds(double minX, double minZ, double maxX, double maxZ) {}
    }

    public interface PlayerFilesAccess {
        Map<UUID, ServerStatsCounter> roe$fixedStats();

        Map<UUID, PlayerAdvancements> roe$fixedAdvancements();
    }

    public interface StatsAccess {
        Path roe$fixedStatsPath();

        /** Transfers ownership of a new JSON value produced from the live native state. */
        JsonElement roe$fixedStatsJson();
    }

    public interface AdvancementsAccess {
        Path roe$fixedAdvancementsPath();

        /** Transfers ownership of a new JSON value produced from the live native state. */
        JsonElement roe$fixedAdvancementsJson();
    }

    public interface ScoreboardAccess {
        ScoreboardSaveData.Packed roe$fixedScoreboard();
    }

    public static void attach(MinecraftServer server) {
        if (server.isDedicatedServer() && (ENABLED
                || FixedC2meDistribution.nativeBackupRequested() && FixedC2meDistribution.enabled())) {
            active = new FixedCheckpointAux(server);
        }
    }

    public static void detach(MinecraftServer server) {
        var aux = active;
        if (aux != null && aux.server == server) {
            active = null;
        }
    }

    public static boolean observes(Path path) {
        var aux = active;
        return aux != null && absolute(path).startsWith(aux.root);
    }

    public static void requireHealthy(MinecraftServer server) throws IOException {
        var aux = active;
        if (aux == null || aux.server != server) {
            throw new IOException("Native SavedData and player ownership are unavailable");
        }
        aux.requireUnblocked();
    }

    static boolean ownsOptionalModule(String id) {
        return FixedCustomNameData.MOD_ID.equals(id) && FixedCustomNameData.available()
                || InventoryRosterCompatibility.MOD_ID.equals(id) && InventoryRosterCompatibility.supported();
    }

    static boolean ownsOptionalArchivePath(Path file) {
        if (InventoryRosterCut.FILE.equals(file)) {
            return InventoryRosterCompatibility.embeddedOwner() || InventoryRosterCompatibility.supported();
        }
        return (FixedCustomNameData.LEGACY_FILE.equals(file)
                || Path.of("data", FixedCustomNameData.MOD_ID, "names.dat").equals(file))
                && FixedCustomNameData.available();
    }

    public static void verifySavedDataThread(Path path, SavedDataType<?> type, String operation) {
        var aux = active;
        if (aux != null && !aux.server.isSameThread() && absolute(path).startsWith(aux.root)) {
            aux.recordSavedDataThreadViolation(type, operation);
        }
    }

    private void recordSavedDataThreadViolation(SavedDataType<?> type, String operation) {
        if (!savedDataThreadViolation.compareAndSet(false, true)) {
            return;
        }
        var trace = new IllegalStateException(SAVED_DATA_THREAD_FAILURE);
        StackTraceElement[] frames = trace.getStackTrace();
        if (frames.length > MAX_DIAGNOSTIC_FRAMES) {
            trace.setStackTrace(Arrays.copyOf(frames, MAX_DIAGNOSTIC_FRAMES));
        }
        LOGGER.warn("ROE SavedData thread violation: operation={} type={} thread={}",
                operation, type.id(), Thread.currentThread().getName(), trace);
    }

    public static void failed(Path path, String source) {
        var aux = active;
        if (aux != null && absolute(path).startsWith(aux.root)) {
            aux.blocker = source;
        }
    }

    public static void nativePlayerNbt(Path path, CompoundTag data) {
        var aux = active;
        if (aux != null && aux.canRecord(path)) {
            try {
                aux.remember(path, new NbtPayload(data));
            } catch (RuntimeException error) {
                aux.blocker = "auxiliary player NBT could not be detached";
            }
        }
    }

    /** Accepts the fresh JSON tree created by the vanilla save method. */
    public static void nativePlayerJson(Path path, JsonElement data) {
        var aux = active;
        if (aux != null && aux.canRecord(path)) {
            try {
                aux.remember(path, new JsonPayload(new CheckpointJsonPayload(data, () -> true)));
            } catch (IOException | RuntimeException error) {
                aux.blocker = "auxiliary player JSON could not be detached";
            }
        }
    }

    private boolean canRecord(Path path) {
        if (!absolute(path).startsWith(root) || blocker != null || savedDataThreadViolation.get()) {
            return false;
        }
        if (!server.isSameThread()) {
            blocker = "auxiliary player state write outside simulation thread";
            return false;
        }
        return true;
    }

    private void remember(Path path, Payload data) {
        try {
            Path key = relative(path);
            long size = data.size();
            Payload previous = playerFiles.get(key);
            long next = journalRetainedBytes + size - (previous == null ? 0 : previous.size());
            long nextNbt = journalNbtBytes + nbtBytes(data) - nbtBytes(previous);
            if (next > MAX_RETAINED_BYTES || nextNbt > MAX_CAPTURE_BYTES
                    || previous == null && playerFiles.size() >= MAX_JOURNAL_ENTRIES) {
                blocker = "auxiliary player version journal capacity exceeded";
                return;
            }
            playerFiles.put(key, data);
            journalRetainedBytes = next;
            journalNbtBytes = nextNbt;
        } catch (IOException error) {
            blocker = "auxiliary player version path escaped the world root";
        }
    }

    /** Test hook for the native lanes. The caller supplies the independently sealed cold files. */
    public static Snapshot captureForVerification(MinecraftServer server, long gameTime, UUID batch,
                                                  long deadlineNanos) throws IOException {
        var aux = active;
        if (aux == null || aux.server != server || !server.isSameThread()
                || server.overworld().getGameTime() != gameTime) {
            throw new IOException("auxiliary capture requires the provisioned simulation thread and cut time");
        }
        return aux.capture(gameTime, batch, deadlineNanos);
    }

    private Snapshot capture(long gameTime, UUID batch, long deadlineNanos) throws IOException {
        requireUnblocked();
        if (RealPlayerSessions.hasActiveSession(server)) {
            throw new IOException("active offline-inventory session has separate persistence ownership");
        }
        var capture = new Capture(deadlineNanos, playerFiles, journalRetainedBytes, journalNbtBytes);
        if (customNameAvailable) {
            capture.expectedAbsent.add(FixedCustomNameData.LEGACY_FILE);
        }
        capture.check();
        var levelData = server.getWorldData().createTag(null);
        if (levelData.getLongOr("Time", -1) != gameTime) {
            throw new IOException("level.dat time differs from the auxiliary cut");
        }
        if (batch != null) {
            levelData.putString(CheckpointSaveBatch.LEVEL_TAG, batch.toString());
        }
        CompoundTag levelFile = new CompoundTag();
        levelFile.put("Data", levelData);
        capture.put(relative(server.getWorldPath(LevelResource.LEVEL_DATA_FILE)), new NbtPayload(levelFile));

        var registries = server.registryAccess().createSerializationContext(NbtOps.INSTANCE);
        var global = server.getDataStorage();
        var seen = Collections.newSetFromMap(new IdentityHashMap<SavedDataStorage, Boolean>());
        seen.add(global);
        captureStorage(capture, global, true, registries);
        for (var level : server.getAllLevels()) {
            capture.check();
            var storage = level.getDataStorage();
            if (!seen.add(storage)) {
                throw new IOException("multiple level owners exposed the same SavedData storage");
            }
            if (level.getGameTime() != gameTime) {
                throw new IOException("dimension game time differs from the auxiliary cut");
            }
            captureStorage(capture, storage, false, registries);
        }
        Path scoreboard = dataPath((StorageAccess) global, ScoreboardSaveData.TYPE);
        var objectives = server.getScoreboard();
        // The public score table is live while ScoreboardSaveData is refreshed only by native saving.
        if (objectives.getObjectives().size() > 256 || objectives.getTrackedPlayers().size() > 1024
                || objectives.getPlayerTeams().size() > 256) {
            throw new IOException("auxiliary scoreboard cardinality exceeded");
        }
        capture.check();
        capture.put(scoreboard, new NbtPayload(encode(ScoreboardSaveData.TYPE,
                new ScoreboardSaveData(((ScoreboardAccess) objectives).roe$fixedScoreboard()), registries)));

        capturePlayers(capture);
        if (inventoryRosterAvailable) {
            long rosterGeneration = InventoryRosterCut.stamp(server);
            var roster = InventoryRosterCut.capture(server, rosterGeneration);
            if (roster.absent()) {
                capture.expectedAbsent.add(InventoryRosterCut.FILE);
            } else {
                capture.put(InventoryRosterCut.FILE, new RawPayload(roster.bytes()));
            }
            capture.expectedAbsent.add(InventoryRosterCut.TEMP_FILE);
        }
        capture.check();
        requireUnblocked();
        return new Snapshot(Map.copyOf(capture.files), Set.copyOf(capture.expectedAbsent), Set.copyOf(capture.playerOwned),
                Map.copyOf(capture.activePlayers));
    }

    private void requireUnblocked() throws IOException {
        if (savedDataThreadViolation.get()) {
            throw new IOException(SAVED_DATA_THREAD_FAILURE);
        }
        if (blocker != null) {
            throw new IOException(blocker);
        }
    }

    private void captureStorage(Capture capture, SavedDataStorage storage, boolean global,
                                net.minecraft.resources.RegistryOps<Tag> ops) throws IOException {
        var access = (StorageAccess) storage;
        if (access.roe$fixedReadFailed()) {
            throw new IOException("a SavedData deserialization reported incomplete state");
        }
        var cache = access.roe$fixedDataCache();
        if (cache.size() > MAX_CAPTURE_ENTRIES) {
            throw new IOException("auxiliary SavedData cache capacity exceeded");
        }
        Set<Path> unique = new HashSet<>();
        for (var entry : cache.entrySet()) {
            capture.check();
            var type = entry.getKey();
            Path path = dataPath(access, type);
            if (!unique.add(path)) {
                throw new IOException("multiple SavedData types claim " + path);
            }
            boolean attachment = type.id().toString().equals(ATTACHMENTS);
            boolean customName = FixedCustomNameData.owns(type, global);
            String expected = attachment || customName ? null : FixedNativeSavedData.expectedType(type);
            if (entry.getValue().isEmpty()) {
                capture.expectedAbsent.add(path);
                continue;
            }
            SavedData data = entry.getValue().orElseThrow();
            if (global && type == ScoreboardSaveData.TYPE) {
                continue;
            }
            if (!attachment && !customName && !data.getClass().getName().equals(expected)) {
                throw new IOException("SavedData value does not match its native owner: " + type.id());
            }
            CompoundTag file;
            if (attachment) {
                file = FixedNativeSavedData.emptyAttachments(data);
            } else if (customName) {
                file = FixedCustomNameData.capture(data, ops);
            } else {
                file = encode(type, data, ops);
            }
            capture.put(path, new NbtPayload(file));
        }
    }

    private Path dataPath(StorageAccess storage, SavedDataType<?> type) throws IOException {
        Path folder = absolute(storage.roe$fixedDataFolder());
        Path path = absolute(type.id().withSuffix(".dat").resolveAgainst(folder));
        if (!path.startsWith(folder)) {
            throw new IOException("SavedData key points outside its native folder");
        }
        return relative(path);
    }

    @SuppressWarnings("unchecked")
    private static <T extends SavedData> CompoundTag encode(SavedDataType<T> type, SavedData value,
                                                           net.minecraft.resources.RegistryOps<Tag> ops) throws IOException {
        Tag data = type.codec().encodeStart(ops, (T) value)
                .getOrThrow(message -> new IOException("could not encode native SavedData " + type.id() + ": " + message));
        CompoundTag file = NbtUtils.addCurrentDataVersion(new CompoundTag());
        file.put("data", data);
        return file;
    }

    private void capturePlayers(Capture capture) throws IOException {
        var playerList = server.getPlayerList();
        var access = (PlayerFilesAccess) playerList;
        var players = playerList.getPlayers();
        if (players.size() > MAX_PLAYERS || access.roe$fixedStats().size() > MAX_CAPTURE_ENTRIES
                || access.roe$fixedAdvancements().size() > MAX_CAPTURE_ENTRIES) {
            throw new IOException("auxiliary active player capacity exceeded");
        }
        for (ServerPlayer player : players) {
            capture.check();
            if (player.isRemoved() || playerList.getPlayersByUUID().get(player.getUUID()) != player) {
                throw new IOException("live player ownership is in transition");
            }
            var problems = new ProblemReporter.Collector(player.problemPath());
            var output = TagValueOutput.createWithContext(problems, player.registryAccess());
            player.saveWithoutId(output);
            if (!problems.isEmpty()) {
                throw new IOException("native player serializer reported incomplete state");
            }
            CompoundTag data = output.buildResult();
            if (!data.read("UUID", UUIDUtil.CODEC).filter(player.getUUID()::equals).isPresent()) {
                throw new IOException("native player data UUID disagrees with the owner");
            }
            capture.observePlayerEntities(player, data);
            Path path = server.getWorldPath(LevelResource.PLAYER_DATA_DIR).resolve(player.getStringUUID() + ".dat");
            NbtPayload payload = new NbtPayload(data);
            capture.put(relative(path), payload);
            capture.activePlayers.put(player.getUUID(), payload);
        }
        for (var counter : access.roe$fixedStats().values()) {
            capture.check();
            var stats = (StatsAccess) counter;
            capture.putJson(relative(stats.roe$fixedStatsPath()), stats.roe$fixedStatsJson());
        }
        for (var advancement : access.roe$fixedAdvancements().values()) {
            capture.check();
            var progress = (AdvancementsAccess) advancement;
            capture.putJson(relative(progress.roe$fixedAdvancementsPath()), progress.roe$fixedAdvancementsJson());
        }
    }

    private Path relative(Path path) throws IOException {
        Path target = absolute(path);
        if (target.equals(root) || !target.startsWith(root)) {
            throw new IOException("auxiliary file escaped the world root");
        }
        return root.relativize(target);
    }

    private static Path absolute(Path path) {
        return path.toAbsolutePath().normalize();
    }

    private static final class Capture {
        final long deadline;
        final Map<Path, Payload> files;
        final Set<Path> expectedAbsent = new HashSet<>();
        final Set<UUID> playerOwned = new HashSet<>();
        final Map<UUID, NbtPayload> activePlayers = new HashMap<>();
        long retainedBytes;
        long nbtBytes;

        Capture(long deadline, Map<Path, Payload> journal, long retainedBytes, long nbtBytes) {
            this.deadline = deadline;
            this.files = new LinkedHashMap<>(journal);
            this.retainedBytes = retainedBytes;
            this.nbtBytes = nbtBytes;
        }

        void check() throws IOException {
            if (!hasTime()) {
                throw new IOException("auxiliary capture elapsed budget exceeded");
            }
        }

        private boolean hasTime() {
            return System.nanoTime() - deadline < 0;
        }

        void putJson(Path path, JsonElement value) throws IOException {
            check();
            put(path, new JsonPayload(new CheckpointJsonPayload(value, this::hasTime)));
        }

        void put(Path path, Payload payload) throws IOException {
            check();
            Payload previous = files.put(path, payload);
            retainedBytes += payload.size() - (previous == null ? 0 : previous.size());
            nbtBytes += nbtBytes(payload) - nbtBytes(previous);
            if (retainedBytes > MAX_RETAINED_BYTES || nbtBytes > MAX_CAPTURE_BYTES || files.size() > MAX_CAPTURE_ENTRIES) {
                throw new IOException("auxiliary capture file or byte budget exceeded");
            }
            expectedAbsent.remove(path);
        }

        void observePlayerEntities(ServerPlayer player, CompoundTag data) throws IOException {
            if (player.isVehicle() || player.isPassenger() && !player.getRootVehicle().hasExactlyOnePlayerPassenger()) {
                throw new IOException("unsupported multi-owner suspended player vehicle graph");
            }
            var vehicle = data.getCompound("RootVehicle");
            if (player.isPassenger()) {
                var root = vehicle.orElseThrow(() -> new IOException("riding player has no native RootVehicle tag"));
                var entity = root.getCompound("Entity").orElseThrow(() -> new IOException("RootVehicle has no entity"));
                if (!entity.read("UUID", UUIDUtil.CODEC).filter(player.getRootVehicle().getUUID()::equals).isPresent()) {
                    throw new IOException("RootVehicle UUID disagrees with live root");
                }
                observeEntity(entity);
            } else if (vehicle.isPresent()) {
                throw new IOException("native player data includes a vehicle without a live owner");
            }
            // Vanilla represents each tracked pearl in the player's dat instead of a region slot.
            for (Tag tag : data.getListOrEmpty("ender_pearls")) {
                if (!(tag instanceof CompoundTag entity)) {
                    throw new IOException("invalid player ender pearl entity");
                }
                observeEntity(entity);
            }
        }

        private void observeEntity(CompoundTag entity) throws IOException {
            check();
            UUID uuid = entity.read("UUID", UUIDUtil.CODEC).orElseThrow(() -> new IOException("player entity UUID missing"));
            if (!playerOwned.add(uuid)) {
                throw new IOException("a suspended entity has multiple player owners");
            }
            for (Tag tag : entity.getListOrEmpty("Passengers")) {
                if (!(tag instanceof CompoundTag passenger)) {
                    throw new IOException("invalid player-owned passenger tag");
                }
                observeEntity(passenger);
            }
        }
    }

    /** Only detached value trees and paths are sent to the staging worker. */
    public static final class Snapshot {
        private final Map<Path, Payload> files;
        private final Set<Path> expectedAbsent;
        private final Set<UUID> playerOwned;
        private final Map<UUID, NbtPayload> activePlayers;

        private Snapshot(Map<Path, Payload> files, Set<Path> expectedAbsent, Set<UUID> playerOwned,
                         Map<UUID, NbtPayload> activePlayers) {
            this.files = files;
            this.expectedAbsent = expectedAbsent;
            this.playerOwned = playerOwned;
            this.activePlayers = activePlayers;
        }

        public Set<UUID> playerOwnedEntities() {
            return playerOwned;
        }

        /** The worker may inspect independent copies of the online player roots. */
        public Map<UUID, CompoundTag> activePlayerFiles() {
            var copies = new HashMap<UUID, CompoundTag>();
            activePlayers.forEach((id, payload) -> copies.put(id, payload.value.copy()));
            return Map.copyOf(copies);
        }

        public int fileCount() {
            return files.size();
        }

        /** Tests use a distinct directory materialized from the independently sealed cold baseline. */
        public void writeVerificationOverlay(Path stageWorld) throws IOException {
            writeVerificationOverlay(stageWorld, null);
        }

        public void writeVerificationOverlay(Path stageWorld, CheckpointEntityPoi.Capture entities) throws IOException {
            writeVerificationOverlay(stageWorld, entities, () -> true);
        }

        void writeVerificationOverlay(Path stageWorld, CheckpointEntityPoi.Capture entities,
                                      BooleanSupplier eligible) throws IOException {
            var replacements = new IdentityHashMap<Payload, CompoundTag>();
            if (entities != null) {
                for (var entry : activePlayers.entrySet()) {
                    CheckpointJsonPayload.requireEligible(eligible);
                    var payload = entry.getValue();
                    CompoundTag archive = entities.archivePlayerFile(entry.getKey(), payload.value());
                    if (archive != payload.value()) {
                        replacements.put(payload, archive);
                    }
                }
            }
            for (Path path : expectedAbsent) {
                CheckpointJsonPayload.requireEligible(eligible);
                if (!Files.notExists(stageWorld.resolve(path), LinkOption.NOFOLLOW_LINKS)) {
                    throw new IOException("cold SavedData exists for an absent in-memory owner: " + path);
                }
            }
            long remaining = MAX_CAPTURE_BYTES;
            for (var entry : files.entrySet()) {
                CheckpointJsonPayload.requireEligible(eligible);
                Path path = stageWorld.resolve(entry.getKey());
                Files.createDirectories(path.getParent());
                var payload = entry.getValue();
                var replacement = replacements.get(payload);
                if (replacement == null) {
                    remaining -= payload.write(path, remaining, eligible);
                } else {
                    remaining -= writeNbt(replacement, payload.size(), path, remaining);
                }
            }
        }
    }

    private interface Payload {
        long size();

        long write(Path path, long remaining, BooleanSupplier eligible) throws IOException;
    }

    private static long nbtBytes(Payload payload) {
        return payload instanceof NbtPayload nbt ? nbt.size() : 0L;
    }

    private static long writeNbt(CompoundTag value, long size, Path path, long remaining) throws IOException {
        if (size > remaining) {
            throw new IOException("Auxiliary archive aggregate output byte capacity exceeded");
        }
        NbtIo.writeCompressed(value, path);
        return size;
    }

    private record RawPayload(byte[] value) implements Payload {
        @Override
        public long size() {
            return value.length;
        }

        @Override
        public long write(Path path, long remaining, BooleanSupplier eligible) throws IOException {
            CheckpointJsonPayload.requireEligible(eligible);
            if (value.length > remaining) {
                throw new IOException("Auxiliary archive aggregate output byte capacity exceeded");
            }
            Files.write(path, value);
            return value.length;
        }
    }

    private record NbtPayload(CompoundTag value, long size) implements Payload {
        NbtPayload(CompoundTag value) {
            this(value, value.sizeInBytes());
        }

        NbtPayload {
            if (size > MAX_FILE_BYTES) {
                throw new IllegalArgumentException("auxiliary NBT file capacity exceeded");
            }
            value = value.copy();
        }

        @Override
        public long write(Path path, long remaining, BooleanSupplier eligible) throws IOException {
            return writeNbt(value, size, path, remaining);
        }
    }

    private record JsonPayload(CheckpointJsonPayload value) implements Payload {
        @Override
        public long size() {
            return value.retainedBytes();
        }

        @Override
        public long write(Path path, long remaining, BooleanSupplier eligible) throws IOException {
            return value.write(path, Math.min(MAX_FILE_BYTES, remaining), eligible);
        }
    }
}
