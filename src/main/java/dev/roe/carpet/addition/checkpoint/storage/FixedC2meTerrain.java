package dev.roe.carpet.addition.checkpoint.storage;

import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.chunk.storage.RegionStorageInfo;
import net.minecraft.world.level.chunk.storage.SerializableChunkData;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.storage.LevelResource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Records native terrain ownership independently of either the region file or the scheduler's current holder. */
public final class FixedC2meTerrain {
    public static final String ENABLE = FixedC2meDistribution.ENABLE;
    private static final Logger LOGGER = LoggerFactory.getLogger("Carpet ROE fixed C2ME");
    private static final int MAX_KEYS = 32768;
    private static final int MAX_PENDING = 4096;
    private static final long MAX_RETAINED_BYTES = 256L << 20;
    private static final Executor READ_ENCODER = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(MAX_PENDING), task -> Thread.ofPlatform()
            .daemon().name("ROE terrain read encoder").unstarted(task));
    private static volatile Session active;

    private FixedC2meTerrain() {}

    private record Key(ResourceKey<Level> dimension, ChunkPos pos) {}

    private enum Phase {
        DISK_READ, GENERATING, FULL, FULL_DOWNGRADE, UNLOAD, DIRTY, CLEAN, NON_FULL_SKIPPED, BROKEN_SKIPPED, COLD
    }

    private record State(Object holder, long generation, Phase phase, Version version, String source) {}

    public record Cut(long tick, long sequence, long generation, String source, Version version) {}

    private record Content(byte[] memory, FixedC2meDiskProof disk) {}

    public static final class Version {
        private final Session owner;
        private final Key key;
        private final long sequence;
        private final long tick;
        private final long generation;
        private final String source;
        private final boolean counted;
        private final CompletableFuture<Content> content = new CompletableFuture<>();
        private final AtomicLong retained = new AtomicLong();
        private final AtomicInteger pins = new AtomicInteger(1);

        private Version(Session owner, Key key, long sequence, long tick, long generation, String source,
                        boolean counted) {
            this.owner = owner;
            this.key = key;
            this.sequence = sequence;
            this.tick = tick;
            this.generation = generation;
            this.source = source;
            this.counted = counted;
        }

        public String describe() {
            return source + "@" + tick + "." + sequence + "/" + generation;
        }

        public boolean ready() {
            return content.isDone() && !failed();
        }

        public boolean failed() {
            return content.isCompletedExceptionally()
                    || (!counted && content.isDone() && owner.diskWinners.get(key) != this);
        }

        public CompoundTag readReady() throws IOException {
            var payload = content.getNow(null);
            if (payload == null) {
                throw new IOException("Native payload remains unresolved for " + key);
            }
            if (payload.disk != null) {
                requireDiskWinner();
                var tag = payload.disk.read(key.pos);
                requireDiskWinner();
                return tag;
            }
            try (var input = new DataInputStream(new ByteArrayInputStream(payload.memory))) {
                var tag = NbtIo.read(input);
                if (input.read() != -1 || tag.getIntOr("xPos", Integer.MIN_VALUE) != key.pos.x()
                        || tag.getIntOr("zPos", Integer.MIN_VALUE) != key.pos.z()) {
                    throw new IOException("Native payload does not match " + key);
                }
                return tag;
            }
        }

        private void requireDiskWinner() throws IOException {
            if (owner.unhealthy.get() != null || owner.diskWinners.get(key) != this) {
                throw new IOException("Native terrain disk witness is no longer authoritative for " + key);
            }
        }

        private void finish(byte[] bytes, Throwable failure) {
            if (failure != null) {
                if (content.completeExceptionally(failure) && counted) {
                    owner.pending.decrementAndGet();
                }
                return;
            }
            long total = owner.retained.addAndGet(bytes.length);
            if (total > MAX_RETAINED_BYTES) {
                owner.retained.addAndGet(-bytes.length);
                var full = new IOException("terrain retention exceeds the byte limit");
                owner.unhealthy.compareAndSet(null, full);
                finish(null, full);
                return;
            }
            retained.set(bytes.length);
            if (content.complete(new Content(bytes, null))) {
                owner.pending.decrementAndGet();
            }
            if (pins.get() == 0) {
                releaseBytes();
            }
        }

        private void unpin() {
            if (pins.decrementAndGet() == 0) {
                releaseBytes();
            }
        }

        private void pin() {
            int holders = pins.getAndUpdate(count -> count == 0 ? 0 : count + 1);
            if (holders == 0) {
                throw new IllegalStateException("Native terrain version was already superseded for " + key);
            }
        }

        private void releaseBytes() {
            owner.retained.addAndGet(-retained.getAndSet(0));
        }
    }

    private static final class Session {
        private final MinecraftServer server;
        private final Map<Key, State> states = new ConcurrentHashMap<>();
        private final Map<Key, Version> diskWinners = new ConcurrentHashMap<>();
        private final FixedC2meDiskProof.NativeIdentities<Version> debtPayloads = new FixedC2meDiskProof.NativeIdentities<>();
        private final FixedC2meDiskProof.NativeIdentities<Version> debtTokens = new FixedC2meDiskProof.NativeIdentities<>();
        private final AtomicLong sequence = new AtomicLong();
        private final AtomicLong generations = new AtomicLong();
        private final AtomicInteger pending = new AtomicInteger();
        private final AtomicLong retained = new AtomicLong();
        private final AtomicReference<Throwable> unhealthy = new AtomicReference<>();
        private final AtomicLong cancellations = new AtomicLong();
        private final AtomicLong cleans = new AtomicLong();
        private final AtomicLong brokenSkips = new AtomicLong();
        private final AtomicLong partialSkips = new AtomicLong();
        private final AtomicLong dirty = new AtomicLong();
        private final AtomicLong nativeSaves = new AtomicLong();
        private final AtomicLong publications = new AtomicLong();
        private final AtomicLong reloads = new AtomicLong();
        private final AtomicLong cleanCertified = new AtomicLong();
        private final AtomicLong cleanRefused = new AtomicLong();
        private final AtomicLong observedReads = new AtomicLong();
        private final AtomicLong capacityDebts = new AtomicLong();
        private final AtomicLong diskRecoveries = new AtomicLong();

        private Session(MinecraftServer server) {
            this.server = server;
        }

        private boolean accepts(Key key) {
            if (states.containsKey(key) || states.size() < MAX_KEYS) {
                return true;
            }
            unhealthy.compareAndSet(null, new IOException("terrain ownership exceeds the key limit"));
            return false;
        }
    }

    public static void attach(MinecraftServer server) {
        if (!FixedC2meDistribution.enabled()) {
            return;
        }
        active = new Session(server);
        LOGGER.info("ROE_C2ME_TERRAIN tracking version={} sha256={}", FixedC2meDistribution.VERSION,
                FixedC2meDistribution.SHA256);
    }

    public static void detach(MinecraftServer server) {
        var session = active;
        if (session != null && session.server == server) {
            active = null;
        }
    }

    public static void onPublication(Object context, String source) {
        event(context, (session, owner, key) -> {
            var phase = switch (source) {
                case "disk" -> Phase.DISK_READ;
                case "generation" -> Phase.GENERATING;
                case "full" -> Phase.FULL;
                case "full-downgrade" -> Phase.FULL_DOWNGRADE;
                default -> throw new IllegalArgumentException(source);
            };
            session.publications.incrementAndGet();
            session.sequence.incrementAndGet();
            session.states.compute(key, (ignored, prior) -> {
                if (phase == Phase.DISK_READ && prior != null && prior.phase() == Phase.COLD) {
                    session.reloads.incrementAndGet();
                }
                return new State(owner.holder(), generation(session, prior, owner.holder()), phase,
                        prior == null ? null : prior.version(), source);
            });
        });
    }

    public static void onDiskPayload(Object context, Optional<CompoundTag> incoming) {
        event(context, (session, owner, key) -> {
            if (incoming.isEmpty()) {
                return;
            }
            // This is the actual decoded native cache/storage winner for this holder. Copy before
            // its parser or downstream world generation can acquire mutable references from it.
            var detached = incoming.orElseThrow().copy();
            var state = session.states.compute(key, (ignored, prior) -> {
                long generation = generation(session, prior, owner.holder());
                var version = newVersion(session, key, generation, -1, "native-read");
                if (prior != null && prior.phase() == Phase.COLD) {
                    session.reloads.incrementAndGet();
                }
                if (prior != null && prior.version() != null) {
                    prior.version().unpin();
                }
                return new State(owner.holder(), generation, Phase.DISK_READ, version, "native-read");
            });
            var version = state.version();
            if (!version.counted) {
                version.finish(null, new IOException("Native read has no write token for overflow recovery"));
                return;
            }
            try {
                READ_ENCODER.execute(() -> finishTag(version, detached));
                session.observedReads.incrementAndGet();
            } catch (RuntimeException failure) {
                version.finish(null, failure);
            }
        });
    }

    public static void onCancel(Object context) {
        event(context, (session, owner, key) -> session.cancellations.incrementAndGet());
    }

    public static void beginUnload(Object context) {
        event(context, (session, owner, key) -> {
            requireMain(session);
            if (owner.chunk() == null) {
                throw new IllegalStateException("C2ME unloading empty holder " + key);
            }
            var phase = Phase.UNLOAD;
            if (owner.broken() && owner.chunk() instanceof ProtoChunk) {
                session.brokenSkips.incrementAndGet();
                phase = Phase.BROKEN_SKIPPED;
            } else if (owner.chunk() instanceof LevelChunk
                    && (owner.reached() == null || !owner.reached().isOrAfter(ChunkStatus.FULL))) {
                session.partialSkips.incrementAndGet();
                phase = Phase.NON_FULL_SKIPPED;
            }
            var selected = phase;
            session.sequence.incrementAndGet();
            session.states.compute(key, (ignored, prior) -> new State(owner.holder(),
                    generation(session, prior, owner.holder()), selected,
                    prior == null ? null : prior.version(), selected.name()));
        });
    }

    public static void afterClaim(boolean dirty, Object context) {
        event(context, (session, owner, key) -> {
            requireMain(session);
            var state = expectUnload(session, owner, key, Phase.UNLOAD);
            if (dirty) {
                session.dirty.incrementAndGet();
                session.states.put(key, new State(state.holder(), state.generation(), Phase.DIRTY,
                        state.version(), "claimed-dirty"));
            } else {
                session.cleans.incrementAndGet();
                var previous = state.version();
                boolean certified = previous != null && !previous.failed() && previous.generation == state.generation()
                        && (previous.source.equals("native-read") || previous.source.equals("native-autosave"));
                (certified ? session.cleanCertified : session.cleanRefused).incrementAndGet();
                replace(session, key, state, new State(state.holder(), state.generation(), Phase.CLEAN,
                        certified ? previous : null, certified ? "native-clean-certified" : "native-clean-unproven"));
            }
            session.sequence.incrementAndGet();
        });
    }

    public static void commitUnload(Object context) {
        event(context, (session, owner, key) -> {
            requireMain(session);
            var state = session.states.get(key);
            if (state == null || state.holder() != owner.holder()) {
                throw new IllegalStateException("untracked C2ME detach " + key);
            }
            // A clean native skip may keep only a bound read or autosave from this holder.
            var version = state.version() != null
                    && state.version().generation == state.generation()
                    && (state.phase() == Phase.DIRTY && state.version().source.equals("c2me-dirty-unload")
                    || state.phase() == Phase.CLEAN && state.source().equals("native-clean-certified"))
                    ? state.version() : null;
            replace(session, key, state, new State(null, state.generation(), Phase.COLD, version, state.source()));
            session.sequence.incrementAndGet();
        });
    }

    public static void bindUnloadSnapshot(ServerLevel level, SerializableChunkData snapshot) {
        var session = active;
        if (session == null || session.server != level.getServer()) {
            return;
        }
        try {
            requireMain(session);
            var key = new Key(level.dimension(), snapshot.chunkPos());
            var state = session.states.get(key);
            if (state == null || state.phase() != Phase.DIRTY) {
                throw new IllegalStateException("C2ME serializer without a prior unload claim " + key);
            }
            detachTags(snapshot);
            var version = newVersion(session, key, state.generation(), level.getGameTime(), "c2me-dirty-unload");
            ((BoundSnapshot) (Object) snapshot).roe$setTerrainVersion(version);
            replace(session, key, state, new State(state.holder(), state.generation(), state.phase(),
                    version, "c2me-dirty-unload"));
        } catch (RuntimeException error) {
            session.unhealthy.compareAndSet(null, error);
        }
    }

    public static void finishUnloadSnapshot(SerializableChunkData snapshot, Object result) {
        var bound = (BoundSnapshot) (Object) snapshot;
        var version = bound.roe$getTerrainVersion();
        if (version == null) {
            return;
        }
        bound.roe$setTerrainVersion(null);
        try {
            var direct = FixedC2meAccess.right(result);
            if (direct.isPresent()) {
                if (version.counted) {
                    version.finish(((byte[]) direct.orElseThrow()).clone(), null);
                } else {
                    version.finish(null, new IOException("Raw terrain serializer cannot certify a disk witness"));
                }
            } else {
                recordTag(version, (CompoundTag) FixedC2meAccess.left(result).orElseThrow());
            }
        } catch (Exception error) {
            version.finish(null, error);
        }
    }

    public static Supplier<CompoundTag> nativeSnapshot(ServerLevel level, SerializableChunkData snapshot,
                                                       Supplier<CompoundTag> original) {
        var session = active;
        if (session == null || session.server != level.getServer()) {
            return original;
        }
        try {
            requireMain(session);
            var key = new Key(level.dimension(), snapshot.chunkPos());
            if (!session.accepts(key)) {
                return original;
            }
            var state = session.states.get(key);
            long generation = state == null ? session.generations.incrementAndGet() : state.generation();
            detachTags(snapshot);
            var version = newVersion(session, key, generation, level.getGameTime(), "native-autosave");
            session.nativeSaves.incrementAndGet();
            replace(session, key, state, new State(state == null ? null : state.holder(), generation,
                    state == null ? Phase.DISK_READ : state.phase(), version, "native-autosave"));
            return () -> {
                try {
                    var tag = original.get();
                    recordTag(version, tag);
                    return tag;
                } catch (RuntimeException | Error error) {
                    version.finish(null, error);
                    throw error;
                }
            };
        } catch (RuntimeException error) {
            session.unhealthy.compareAndSet(null, error);
            return original;
        }
    }

    private static void recordTag(Version version, CompoundTag tag) {
        if (version.counted) {
            finishTag(version, tag);
        } else if (tag == null || !version.owner.debtPayloads.put(tag, version, MAX_KEYS)) {
            version.finish(null, new IOException("Unbound native NBT payload for terrain overflow recovery"));
        }
    }

    public static void bindNativeWrite(RegionStorageInfo info, ChunkPos pos, CompletionStage<?> token, Object either) {
        var session = active;
        if (session == null || !"chunk".equals(info.type()) || either == null) {
            return;
        }
        var nbt = FixedC2meAccess.left(either).orElse(null);
        if (nbt == null) {
            return;
        }
        var version = session.debtPayloads.take(nbt);
        if (version == null) {
            return;
        }
        if (!version.key.equals(new Key(info.dimension(), pos)) || !session.debtTokens.put(token, version, MAX_KEYS)) {
            version.finish(null, new IOException("Native terrain overflow token does not identify its slot"));
        }
    }

    public static void nativePhysicalWrite(RegionStorageInfo info, ChunkPos pos, CompletionStage<?> token,
                                           Path regionPath, ByteBuffer bytes) {
        var session = active;
        if (session == null || !"chunk".equals(info.type())) {
            return;
        }
        Path expected = DimensionType.getStorageFolder(info.dimension(), session.server.getWorldPath(LevelResource.ROOT))
                .resolve("region").resolve("r." + pos.getRegionX() + "." + pos.getRegionZ() + ".mca");
        if (!expected.toAbsolutePath().normalize().equals(regionPath.toAbsolutePath().normalize())) {
            return;
        }
        var key = new Key(info.dimension(), pos);
        if (session.diskWinners.remove(key) != null) {
            session.sequence.incrementAndGet();
        }
        var version = session.debtTokens.take(token);
        if (version == null) {
            return;
        }
        try {
            var state = session.states.get(key);
            if (bytes == null || state == null || state.version() != version || state.generation() != version.generation
                    || !version.key.equals(key)) {
                throw new IOException("Native physical write is no longer the selected owner version for " + key);
            }
            var proof = FixedC2meDiskProof.fromNative(regionPath, bytes);
            session.diskWinners.put(key, version);
            if (version.content.complete(new Content(null, proof))) {
                session.diskRecoveries.incrementAndGet();
            }
            session.sequence.incrementAndGet();
        } catch (IOException failure) {
            version.finish(null, failure);
        }
    }

    public static void nativeFailure(MinecraftServer server, RegionStorageInfo info, ChunkPos pos, Throwable error) {
        var session = active;
        if (session != null && (server == null || session.server == server)) {
            session.unhealthy.compareAndSet(null, error);
            LOGGER.warn("ROE_C2ME_TERRAIN native_failure dimension={} pos={} lane={}",
                    info.dimension().identifier(), pos, info.type(), error);
        }
    }

    public static String state(ServerLevel level, ChunkPos pos) {
        var session = session(level);
        var state = session.states.get(new Key(level.dimension(), pos));
        var holder = FixedC2meAccess.at(level, pos);
        String source = state == null ? "UNSEEN" : state.phase() + "/" + state.source();
        String version = state == null || state.version() == null ? "none" :
                state.version().describe() + ":" + (state.version().failed() ? "failed" : state.version().ready() ? "ready" : "pending");
        return "state=" + source + " holder=" + (holder == null ? "absent" : holder.changing() ? "changing" : "present")
                + " version=" + version;
    }

    public static String stats(ServerLevel level) {
        var session = session(level);
        return "keys=" + session.states.size() + " clean=" + session.cleans + " dirty=" + session.dirty
                + " clean_certified=" + session.cleanCertified + " clean_refused=" + session.cleanRefused
                + " native_read=" + session.observedReads
                + " cancelled=" + session.cancellations + " nonfull_skip=" + session.partialSkips
                + " broken_skip=" + session.brokenSkips + " publication=" + session.publications
                + " reload=" + session.reloads + " native_save=" + session.nativeSaves
                + " pending=" + session.pending + " retained_bytes=" + session.retained
                + " capacity_debts=" + session.capacityDebts + " disk_recoveries=" + session.diskRecoveries
                + " healthy=" + (session.unhealthy.get() == null);
    }

    /** Select one payload for verification. This does not certify physical delivery or whole-world coverage. */
    public static Cut selectColdForVerification(ServerLevel level, ChunkPos pos) {
        var session = session(level);
        long sequence = session.sequence.get();
        if (session.unhealthy.get() != null) {
            throw new IllegalStateException("Native terrain ownership lost", session.unhealthy.get());
        }
        var holder = FixedC2meAccess.at(level, pos);
        var state = session.states.get(new Key(level.dimension(), pos));
        if (holder != null && (holder.chunk() != null || state == null || state.phase() != Phase.COLD)) {
            throw new IllegalStateException("Terrain has a resident or transitioning owner");
        }
        if (state == null || state.phase() != Phase.COLD || state.version() == null) {
            throw new IllegalStateException("Cold terrain has no certified version");
        }
        if (!state.version().counted && !state.version().ready()) {
            throw new IllegalStateException("Cold terrain overflow has no current native disk proof");
        }
        if (sequence != session.sequence.get()) {
            throw new IllegalStateException("Terrain ownership changed during selection");
        }
        state.version().pin();
        return new Cut(level.getGameTime(), sequence, state.generation(), state.source(), state.version());
    }

    public record ColdSlot(ResourceKey<Level> dimension, ChunkPos position, Cut cut) {}

    public static final class ColdCut implements AutoCloseable {
        private final Session session;
        private final List<ColdSlot> slots;
        private final java.util.concurrent.atomic.AtomicBoolean closed = new java.util.concurrent.atomic.AtomicBoolean();

        private ColdCut(Session session, List<ColdSlot> slots) {
            this.session = session;
            this.slots = List.copyOf(slots);
        }

        public List<ColdSlot> slots() {
            return slots;
        }

        public void requireHealthy() throws IOException {
            if (closed.get()) {
                throw new IOException("Native terrain ownership was released");
            }
            requireSessionHealthy();
        }

        void requireSessionHealthy() throws IOException {
            var failure = session.unhealthy.get();
            if (active != session || failure != null) {
                throw new IOException("Native terrain ownership no longer validates", failure);
            }
        }

        @Override
        public void close() {
            if (closed.compareAndSet(false, true)) {
                slots.forEach(slot -> release(slot.cut()));
            }
        }
    }

    /**
     * Chooses every known cold version outside the detached resident inventory.
     * Untouched coordinates still require a separately verified, offline baseline.
     */
    public static ColdCut selectColdOutsideResidents(MinecraftServer server, FixedC2meActiveTerrain.Cut resident,
                                                     long deadlineNanos) throws IOException {
        var session = active;
        if (session == null || session.server != server || !server.isSameThread()
                || server.overworld().getGameTime() != resident.tick()) {
            throw new IOException("Cold terrain selection does not belong to the resident cut");
        }
        var failure = session.unhealthy.get();
        if (failure != null) {
            throw new IOException("Native terrain ownership lost", failure);
        }
        long sequence = session.sequence.get();
        var loaded = new HashMap<ResourceKey<Level>, LongOpenHashSet>();
        for (var dimension : resident.dimensions()) {
            NativeCutDeadline.require(deadlineNanos, "C2ME resident index");
            loaded.put(dimension.dimension(), new LongOpenHashSet(dimension.full() + dimension.partial()));
        }
        int indexed = 0;
        for (var entry : resident.residents()) {
            if ((indexed++ & 63) == 0) {
                NativeCutDeadline.require(deadlineNanos, "C2ME resident index");
            }
            loaded.get(entry.dimension()).add(entry.position().pack());
        }
        var selected = new ArrayList<ColdSlot>();
        try {
            for (var entry : session.states.entrySet()) {
                if (System.nanoTime() - deadlineNanos >= 0) {
                    throw new IOException("Cold terrain selection exceeded the cut budget");
                }
                var key = entry.getKey();
                var positions = loaded.get(key.dimension());
                if (positions != null && positions.contains(key.pos().pack())) {
                    continue;
                }
                var state = entry.getValue();
                var version = state.version();
                if (state.phase() != Phase.COLD || version == null || version.failed()
                        || version.generation != state.generation()) {
                    throw new IOException("Missing a native cold terrain version at "
                            + key.dimension().identifier() + " " + key.pos() + " (" + state.phase() + "/" + state.source() + ")");
                }
                version.pin();
                var cut = new Cut(resident.tick(), sequence, state.generation(), state.source(), version);
                selected.add(new ColdSlot(key.dimension(), key.pos(), cut));
            }
            NativeCutDeadline.require(deadlineNanos, "C2ME cold terrain");
            if (sequence != session.sequence.get()) {
                throw new IOException("Cold terrain changed during selection");
            }
            var result = new ColdCut(session, selected);
            result.requireHealthy();
            return result;
        } catch (IOException | RuntimeException error) {
            selected.forEach(slot -> release(slot.cut()));
            throw error;
        }
    }

    public static CompletableFuture<CompoundTag> resolve(Cut cut, Executor worker) {
        var version = cut.version();
        return version.content.thenApplyAsync(bytes -> {
            if (version.owner.unhealthy.get() != null) {
                throw new IllegalStateException("Native terrain ownership lost", version.owner.unhealthy.get());
            }
            try {
                return version.readReady();
            } catch (IOException error) {
                throw new java.util.concurrent.CompletionException(error);
            }
        }, worker);
    }

    /** Wait and decode on the archive worker so a native producer only publishes the completed version. */
    static CompoundTag awaitForArchive(Cut cut, long deadline) throws IOException, InterruptedException, TimeoutException {
        var version = cut.version();
        try {
            version.content.get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
        } catch (ExecutionException failure) {
            throw new IOException("Native terrain payload could not be read for " + version.key, failure.getCause());
        }
        var failure = version.owner.unhealthy.get();
        if (failure != null) {
            throw new IOException("Native terrain ownership lost", failure);
        }
        return version.readReady();
    }

    public static void release(Cut cut) {
        cut.version().unpin();
    }

    public interface BoundSnapshot {
        Version roe$getTerrainVersion();
        void roe$setTerrainVersion(Version version);
    }

    private static void finishTag(Version version, CompoundTag tag) {
        try {
            var bytes = new java.io.ByteArrayOutputStream();
            try (var output = new java.io.DataOutputStream(bytes)) {
                NbtIo.write(tag, output);
            }
            version.finish(bytes.toByteArray(), null);
        } catch (Exception error) {
            version.finish(null, error);
        }
    }

    static void detachTags(SerializableChunkData snapshot) {
        detachTags(snapshot, Long.MAX_VALUE);
    }

    static void detachTags(SerializableChunkData snapshot, long deadline) {
        FixedFabricAttachmentCut.detach(snapshot, deadline);
        var blockEntities = snapshot.blockEntities();
        for (int index = 0; index < blockEntities.size(); index++) {
            NativeCutDeadline.require(deadline, "C2ME detached block entities");
            blockEntities.set(index, blockEntities.get(index).copy());
        }
        var entities = snapshot.entities();
        for (int index = 0; index < entities.size(); index++) {
            NativeCutDeadline.require(deadline, "C2ME detached terrain entities");
            entities.set(index, entities.get(index).copy());
        }
    }

    private static Version newVersion(Session session, Key key, long generation, long tick, String source) {
        boolean counted = reservePayload(session.pending);
        if (!counted) {
            session.capacityDebts.incrementAndGet();
        }
        return new Version(session, key, session.sequence.incrementAndGet(), tick, generation, source, counted);
    }

    private static boolean reservePayload(AtomicInteger pending) {
        return pending.getAndUpdate(current -> current < MAX_PENDING ? current + 1 : current) < MAX_PENDING;
    }

    private static void replace(Session session, Key key, State prior, State next) {
        session.states.put(key, next);
        if (prior != null && prior.version() != null && prior.version() != next.version()) {
            prior.version().unpin();
        }
    }

    private static State expectUnload(Session session, FixedC2meAccess.Owner owner, Key key, Phase phase) {
        var state = session.states.get(key);
        if (state == null || state.phase() != phase || state.holder() != owner.holder()) {
            throw new IllegalStateException("Unexpected C2ME unload claim " + key);
        }
        return state;
    }

    private static long generation(Session session, State prior, Object holder) {
        return prior != null && prior.holder() == holder ? prior.generation() : session.generations.incrementAndGet();
    }

    private static Session session(ServerLevel level) {
        var session = Objects.requireNonNull(active, "Fixed C2ME terrain tracking is disabled");
        if (session.server != level.getServer()) {
            throw new IllegalStateException("Terrain session differs from the level");
        }
        requireMain(session);
        return session;
    }

    private static void requireMain(Session session) {
        if (!session.server.isSameThread()) {
            throw new IllegalStateException("Terrain capture requires the simulation thread");
        }
    }

    @FunctionalInterface
    private interface Event {
        void accept(Session session, FixedC2meAccess.Owner owner, Key key);
    }

    private static void event(Object context, Event event) {
        var session = active;
        if (session == null || session.unhealthy.get() != null) {
            return;
        }
        try {
            var owner = FixedC2meAccess.owner(context);
            var key = new Key(owner.level().dimension(), owner.pos());
            if (owner.level().getServer() == session.server && session.accepts(key)) {
                event.accept(session, owner, key);
            }
        } catch (RuntimeException | LinkageError error) {
            if (session.unhealthy.compareAndSet(null, error)) {
                LOGGER.warn("ROE_C2ME_TERRAIN ownership tracking closed", error);
            }
        }
    }
}
