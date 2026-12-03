package dev.roe.carpet.addition.checkpoint.storage;

import carpet.patches.EntityPlayerMPFake;
import dev.roe.carpet.addition.mixin.CheckpointEntityPoiAccess;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.core.SectionPos;
import net.minecraft.core.UUIDUtil;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.ai.village.poi.PoiSection;
import net.minecraft.world.entity.projectile.throwableitemprojectile.ThrownEnderpearl;
import net.minecraft.world.entity.vehicle.minecart.AbstractMinecart;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.storage.RegionStorageInfo;
import net.minecraft.world.level.entity.EntitySection;
import net.minecraft.world.level.storage.TagValueOutput;

/** Native entity and POI versions since the cold baseline, with resident owners selected at the game boundary. */
public final class CheckpointEntityPoi {
    private static final int MAX_SLOTS = 16_384;
    private static final int MAX_ENTITY_SECTIONS_PER_LEVEL = 32_768;
    private static final long MAX_JOURNAL_BYTES = 32L * 1024 * 1024;
    private static final long MAX_RESIDENT_BYTES = 8L * 1024 * 1024;
    private static volatile Session current;

    private CheckpointEntityPoi() {}

    public enum Lane {
        ENTITIES("entities"), POI("poi");

        private final String directory;

        Lane(String directory) {
            this.directory = directory;
        }

        public String directory() {
            return directory;
        }

        private static Lane from(RegionStorageInfo storage) {
            return switch (storage.type()) {
                case "entities" -> ENTITIES;
                case "poi" -> POI;
                default -> null;
            };
        }
    }

    public record Slot(ResourceKey<Level> dimension, ChunkPos position, Lane lane) {}

    public enum Origin { NATIVE_WRITE, RESIDENT }

    /** A null payload is an explicit slot deletion. Returned NBT belongs to the caller. */
    public static final class Version {
        private final long sequence;
        private final Origin origin;
        private final CompoundTag payload;
        private final long journalBytes;

        private Version(long sequence, Origin origin, CompoundTag payload, long journalBytes) {
            this.sequence = sequence;
            this.origin = origin;
            this.payload = payload;
            this.journalBytes = journalBytes;
        }

        private static Version resident(long sequence, CompoundTag payload) {
            return new Version(sequence, Origin.RESIDENT, payload, 0L);
        }

        public long sequence() {
            return sequence;
        }

        public Origin origin() {
            return origin;
        }

        public CompoundTag copyPayload() {
            return payload == null ? null : payload.copy();
        }
    }

    public record MountedVehicle(UUID root, UUID attachment) {}

    /** The archive must check health again before external publication. */
    public static final class Capture {
        private final Session session;
        private final Map<Slot, Version> versions;
        private final Map<UUID, MountedVehicle> mountedVehicles;
        private final Map<UUID, Set<UUID>> playerPearls;
        private final Set<UUID> playersRestoredByCheckpoint;
        private final long rootCount;

        private Capture(Session session, Map<Slot, Version> versions,
                        Map<UUID, MountedVehicle> mountedVehicles, Map<UUID, Set<UUID>> playerPearls,
                        Set<UUID> playersRestoredByCheckpoint, long rootCount) {
            this.session = session;
            this.versions = Collections.unmodifiableMap(versions);
            this.mountedVehicles = Map.copyOf(mountedVehicles);
            this.playerPearls = Map.copyOf(playerPearls);
            this.playersRestoredByCheckpoint = Set.copyOf(playersRestoredByCheckpoint);
            this.rootCount = rootCount;
        }

        public Map<Slot, Version> versions() {
            return versions;
        }

        public long rootCount() {
            return rootCount;
        }

        public void requireHealthy() {
            session.requireHealthy();
        }

        /** Uses the same active player NBT that will be written into the archive. */
        public void verifyPlayerOwnership(Map<UUID, CompoundTag> playerFiles) {
            for (var claim : mountedVehicles.entrySet()) {
                var player = playerFiles.get(claim.getKey());
                if (player == null || !claim.getValue().equals(readMountedVehicle(player))) {
                    throw rejected("Missing or mismatched player RootVehicle for " + claim.getKey());
                }
            }
            for (var claim : playerPearls.entrySet()) {
                if (!playerFiles.containsKey(claim.getKey())) {
                    throw rejected("Missing ender pearl owner file for " + claim.getKey());
                }
            }
            for (var entry : playerFiles.entrySet()) {
                if (readMountedVehicle(entry.getValue()) != null && !mountedVehicles.containsKey(entry.getKey())) {
                    throw rejected("Unexpected player RootVehicle for " + entry.getKey());
                }
                if (!readPlayerPearls(entry.getValue()).equals(playerPearls.getOrDefault(entry.getKey(), Set.of()))) {
                    throw rejected("Mismatched player ender pearl ownership for " + entry.getKey());
                }
            }
        }

        /**
         * Only checkpoint-managed mounted fake players use this transfer. The checkpoint marker
         * reattaches the same cart before ticks resume, so the cart stays in entity region storage.
         */
        public CompoundTag archivePlayerFile(UUID owner, CompoundTag nativeFile) {
            if (!playersRestoredByCheckpoint.contains(owner)) {
                return nativeFile;
            }
            if (!mountedVehicles.get(owner).equals(readMountedVehicle(nativeFile))) {
                throw rejected("Cannot transfer the checkpoint fake player's RootVehicle for " + owner);
            }
            var result = nativeFile.copy();
            result.remove("RootVehicle");
            return result;
        }
    }

    private static final class Session {
        private final MinecraftServer server;
        private final AtomicReference<String> failure = new AtomicReference<>();
        private final Map<Slot, Version> versions = new HashMap<>();
        private long bytes;
        private long sequence;

        private Session(MinecraftServer server) {
            this.server = server;
        }

        private void fail(String reason) {
            failure.compareAndSet(null, reason);
        }

        private void requireHealthy() {
            String reason = failure.get();
            if (reason != null || current != this) {
                throw rejected(reason == null ? "Storage session closed" : reason);
            }
        }
    }

    private static final class ResidentBudget {
        private final long deadline;
        private long remainingBytes = MAX_RESIDENT_BYTES;
        private long roots;

        private ResidentBudget(long deadline) {
            this.deadline = deadline;
        }

        private void check() {
            if (System.nanoTime() - deadline >= 0) {
                throw rejected("Entity and POI capture exceeded the game-boundary time budget");
            }
        }

        private void charge(CompoundTag payload) {
            check();
            long bytes = payload.sizeInBytes();
            remainingBytes -= bytes;
            if (remainingBytes < 0) {
                throw rejected("Entity and POI capture exceeded the game-boundary NBT budget");
            }
            check();
        }
    }

    public static void start(MinecraftServer server) {
        if (!FixedC2meDistribution.enabled()) {
            return;
        }
        var c2me = FabricLoader.getInstance().getModContainer("c2me");
        if (c2me.isPresent()
                && c2me.orElseThrow().getMetadata().getVersion().getFriendlyString().equals("0.4.2-alpha.0.116+26.3")) {
            current = new Session(server);
        }
    }

    public static void stop(MinecraftServer server) {
        Session session = current;
        if (session != null && session.server == server) {
            current = null;
        }
    }

    /** Called at the native submission site, before writes are queued or coalesced. */
    public static void nativeWrite(RegionStorageInfo storage, ChunkPos pos, CompoundTag payload) {
        Session session = current;
        Lane lane = Lane.from(storage);
        if (session == null || lane == null || session.failure.get() != null) {
            return;
        }
        Slot key = new Slot(storage.dimension(), pos, lane);
        if (!session.server.isSameThread()) {
            session.fail("Off-thread entity or POI write cannot be ordered at " + key);
            return;
        }
        try {
            if (lane == Lane.POI && payload != null) {
                // An empty section map has no records or per-section validity to preserve.
                // A present section with zero records still carries native Valid state.
                if (payload.getCompound("Sections").orElseThrow().isEmpty()) {
                    payload = null;
                }
            }
            if (lane == Lane.ENTITIES && payload != null
                    && (!payload.read("Position", ChunkPos.CODEC).orElseThrow().equals(pos)
                        || payload.getList("Entities").isEmpty())) {
                throw rejected("Entity payload does not match its native slot " + key);
            }
            Version previous = session.versions.get(key);
            if (previous != null && Objects.equals(previous.payload, payload)) {
                return;
            }
            long size = payload == null ? 0L : payload.sizeInBytes();
            long nextBytes = session.bytes - (previous == null ? 0 : previous.journalBytes) + size;
            if (nextBytes > MAX_JOURNAL_BYTES || previous == null && session.versions.size() >= MAX_SLOTS) {
                session.fail("Native entity and POI version retention exceeded its bound at " + key);
                return;
            }
            session.versions.put(key, new Version(++session.sequence, Origin.NATIVE_WRITE,
                    payload == null ? null : payload.copy(), size));
            session.bytes = nextBytes;
        } catch (RuntimeException error) {
            session.fail("Cannot retain native entity or POI version at " + key + ": " + error.getMessage());
        }
    }

    public static void nativeFailure(RegionStorageInfo storage, ChunkPos pos, String reason) {
        Session session = current;
        Lane lane = Lane.from(storage);
        if (session != null && lane != null) {
            session.fail(reason + " at " + new Slot(storage.dimension(), pos, lane));
        }
    }

    public static boolean tracked(RegionStorageInfo storage) {
        Session session = current;
        return session != null && session.failure.get() == null && Lane.from(storage) != null;
    }

    /**
     * Only the game thread may select versions. The caller provides the shared cut deadline.
     * Native versions handle all keys that no longer have a live authoritative owner.
     */
    public static Capture capture(MinecraftServer server, long deadlineNanos) {
        return capture(server, deadlineNanos, Set.of());
    }

    public static Capture capture(MinecraftServer server, long deadlineNanos, Set<UUID> checkpointFakePlayers) {
        Session session = current;
        if (!server.isSameThread() || session == null || session.server != server) {
            throw rejected("Entity and POI journaling did not start before world initialization");
        }
        session.requireHealthy();
        var budget = new ResidentBudget(deadlineNanos);
        budget.check();
        var selected = new HashMap<>(session.versions);
        var vehicles = new HashMap<UUID, MountedVehicle>();
        var checkpointMounts = new HashMap<UUID, Entity>();
        var playersRestoredByCheckpoint = new HashSet<UUID>();
        var pearlsByPlayer = new HashMap<UUID, Set<UUID>>();
        var playerOwnedPearls = new HashMap<UUID, ThrownEnderpearl>();
        long sequence = ++session.sequence;
        for (var player : server.getPlayerList().getPlayers()) {
            budget.check();
            capturePlayerVehicle(player, vehicles);
            if (checkpointFakePlayers.contains(player.getUUID()) && vehicles.containsKey(player.getUUID())) {
                Entity mount = player.getVehicle();
                if (!(player instanceof EntityPlayerMPFake) || !(mount instanceof AbstractMinecart)
                        || mount != player.getRootVehicle() || mount.getPassengers().size() != 1
                        || mount.getPassengers().getFirst() != player
                        || checkpointMounts.putIfAbsent(mount.getUUID(), mount) != null) {
                    throw rejected("Unsupported mount for checkpoint fake player " + player.getUUID());
                }
                playersRestoredByCheckpoint.add(player.getUUID());
            }
            var pearls = capturePlayerPearls(player, playerOwnedPearls, budget);
            if (!pearls.isEmpty()) {
                pearlsByPlayer.put(player.getUUID(), pearls);
            }
        }
        for (ServerLevel level : server.getAllLevels()) {
            budget.check();
            captureEntities(selected, playerOwnedPearls, checkpointMounts, level, sequence, budget);
            capturePoi(selected, level, sequence, budget);
        }
        if (!checkpointMounts.isEmpty()) {
            throw rejected("A checkpoint fake player's mount did not produce an entity slot");
        }
        var result = new Capture(session, selected, vehicles, pearlsByPlayer, playersRestoredByCheckpoint, budget.roots);
        budget.check();
        session.requireHealthy();
        return result;
    }

    private static void captureEntities(Map<Slot, Version> selected, Map<UUID, ThrownEnderpearl> playerOwnedPearls,
                                        Map<UUID, Entity> checkpointMounts, ServerLevel level, long sequence,
                                        ResidentBudget budget) {
        @SuppressWarnings("unchecked")
        var manager = (CheckpointEntityPoiAccess.Manager<Entity>) ((CheckpointEntityPoiAccess.Level) level)
                .roe$entityManager();
        var sections = manager.roe$sections();
        if (sections.count() > MAX_ENTITY_SECTIONS_PER_LEVEL || manager.roe$entityLoadStatuses().size() > MAX_SLOTS) {
            throw rejected("Entity sections or load states exceed the capture bound in " + level.dimension().identifier());
        }
        var keys = manager.roe$allEntitySaveKeys().iterator();
        var empty = Version.resident(sequence, null);
        while (keys.hasNext()) {
            budget.check();
            long packed = keys.nextLong();
            ChunkPos pos = ChunkPos.unpack(packed);
            boolean loaded = level.areEntitiesLoaded(packed);
            var roots = sections.getExistingSectionsInChunk(packed)
                    .flatMap(EntitySection::getEntities)
                    .iterator();
            ListTag entries = null;
            ProblemReporter.Collector reporter = null;
            while (roots.hasNext()) {
                budget.check();
                Entity entity = roots.next();
                boolean checkpointOwnsMount = checkpointMounts.get(entity.getUUID()) == entity;
                if (!checkpointOwnsMount && !entity.shouldBeSaved()) {
                    continue;
                }
                if (!loaded) {
                    throw rejected("Resident entities waiting for their native slot to merge at "
                            + new Slot(level.dimension(), pos, Lane.ENTITIES));
                }
                if (!entity.chunkPosition().equals(pos) || entity.level() != level) {
                    throw rejected("Entity section membership is changing at " + pos);
                }
                if (entity instanceof ThrownEnderpearl && playerOwnedPearls.get(entity.getUUID()) == entity) {
                    continue;
                }
                if (reporter == null) {
                    reporter = new ProblemReporter.Collector(ChunkAccess.problemPath(pos));
                    entries = new ListTag();
                }
                var output = TagValueOutput.createWithContext(reporter.forChild(entity.problemPath()), level.registryAccess());
                if (entity.save(output)) {
                    CompoundTag entry = output.buildResult();
                    budget.charge(entry);
                    entries.add(entry.copy());
                    budget.roots++;
                    if (checkpointOwnsMount) {
                        checkpointMounts.remove(entity.getUUID());
                    }
                }
            }
            if (reporter != null && !reporter.isEmpty()) {
                throw rejected("Entity encoding reported a problem at " + pos);
            }
            if (!loaded) {
                // A fresh/pending slot without saveable roots still belongs to native storage.
                continue;
            }
            var key = new Slot(level.dimension(), pos, Lane.ENTITIES);
            if (entries == null || entries.isEmpty()) {
                putSelected(selected, key, empty);
            } else {
                var payload = NbtUtils.addCurrentDataVersion(new CompoundTag());
                payload.store("Position", ChunkPos.CODEC, pos);
                payload.put("Entities", entries);
                putSelected(selected, key, Version.resident(sequence, payload));
            }
        }
    }

    private static void capturePlayerVehicle(ServerPlayer player, Map<UUID, MountedVehicle> vehicles) {
        Entity attachment = player.getVehicle();
        if (attachment == null) {
            return;
        }
        Entity root = player.getRootVehicle();
        if (!root.hasExactlyOnePlayerPassenger()) {
            return;
        }
        if (root.level() != player.level() || root.isRemoved() || attachment.isRemoved()
                || !player.level().areEntitiesLoaded(root.chunkPosition().pack())) {
            throw rejected("Player RootVehicle is not stable for " + player.getUUID());
        }
        if (vehicles.put(player.getUUID(), new MountedVehicle(root.getUUID(), attachment.getUUID())) != null) {
            throw rejected("Player RootVehicle has more than one section owner for " + player.getUUID());
        }
    }

    private static MountedVehicle readMountedVehicle(CompoundTag player) {
        if (!player.contains("RootVehicle")) {
            return null;
        }
        var root = player.getCompound("RootVehicle").orElseThrow();
        return new MountedVehicle(root.getCompound("Entity").orElseThrow().read("UUID", UUIDUtil.CODEC).orElseThrow(),
                root.read("Attach", UUIDUtil.CODEC).orElseThrow());
    }

    private static Set<UUID> capturePlayerPearls(ServerPlayer player, Map<UUID, ThrownEnderpearl> all,
                                                 ResidentBudget budget) {
        if (player.getEnderPearls().isEmpty()) {
            return Set.of();
        }
        var ids = new HashSet<UUID>();
        for (var pearl : player.getEnderPearls()) {
            budget.check();
            if (pearl.isRemoved()) {
                continue;
            }
            if (all.putIfAbsent(pearl.getUUID(), pearl) != null) {
                throw rejected("Ender pearl has more than one active player owner: " + pearl.getUUID());
            }
            ids.add(pearl.getUUID());
        }
        return ids;
    }

    private static Set<UUID> readPlayerPearls(CompoundTag player) {
        if (!player.contains("ender_pearls")) {
            return Set.of();
        }
        var ids = new HashSet<UUID>();
        for (var entry : player.getList("ender_pearls").orElseThrow()) {
            if (!(entry instanceof CompoundTag pearl)
                    || !ids.add(pearl.read("UUID", UUIDUtil.CODEC).orElseThrow())) {
                throw rejected("Unexpected or duplicate player ender pearl");
            }
        }
        return ids;
    }

    private static void capturePoi(Map<Slot, Version> selected, ServerLevel level, long sequence,
                                   ResidentBudget budget) {
        var poi = (CheckpointEntityPoiAccess.Poi) level.getPoiManager();
        var ops = level.registryAccess().createSerializationContext(NbtOps.INSTANCE);
        var dirty = poi.roe$dirtyChunks().iterator();
        while (dirty.hasNext()) {
            budget.check();
            long packed = dirty.nextLong();
            ChunkPos pos = ChunkPos.unpack(packed);
            var key = new Slot(level.dimension(), pos, Lane.POI);
            if (!poi.roe$loadedChunks().contains(packed)) {
                throw rejected("Dirty POI has no completed resident owner at " + key);
            }
            var sections = new CompoundTag();
            for (int y = level.getMinSectionY(); y <= level.getMaxSectionY(); y++) {
                budget.check();
                var section = poi.roe$poiSections().get(SectionPos.of(pos, y).asLong());
                if (section == null || section.isEmpty()) {
                    continue;
                }
                var encoded = PoiSection.Packed.CODEC.encodeStart(ops, section.orElseThrow().pack())
                        .getOrThrow(message -> rejected("Cannot encode POI at " + key + ": " + message));
                sections.put(Integer.toString(y), encoded);
            }
            CompoundTag payload = null;
            if (!sections.isEmpty()) {
                payload = NbtUtils.addCurrentDataVersion(new CompoundTag());
                payload.put("Sections", sections);
                budget.charge(payload);
            }
            putSelected(selected, key, Version.resident(sequence, payload));
        }
    }

    private static void putSelected(Map<Slot, Version> selected, Slot slot, Version version) {
        selected.put(slot, version);
        if (selected.size() > MAX_SLOTS) {
            throw rejected("Entity and POI selected slots exceeded the game-boundary bound");
        }
    }

    private static IllegalStateException rejected(String detail) {
        return new IllegalStateException(detail);
    }
}
