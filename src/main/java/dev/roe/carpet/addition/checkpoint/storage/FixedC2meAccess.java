package dev.roe.carpet.addition.checkpoint.storage;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.StampedLock;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ImposterProtoChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;

/** Names and descriptors are pinned to the exact C2ME distribution that enables the mixins. */
public final class FixedC2meAccess {
    private static final String SYSTEM = "com.ishland.c2me.rewrites.chunksystem.common.";
    private static final String SCHEDULER = "com.ishland.flowsched.scheduler.";
    private static final String EITHER = "com.ibm.asyncutil.util.Either";

    private FixedC2meAccess() {}

    public record Owner(ServerLevel level, ChunkPos pos, Object holder, ChunkAccess chunk,
                        ChunkStatus reached, boolean broken) {}

    public record Observation(Object holder, ChunkAccess chunk, ChunkStatus reached, boolean changing, boolean broken) {}

    private static final class Bindings {
        private static final Method CONTEXT_MAP = method(SYSTEM + "ChunkLoadingContext", "tacs");
        private static final Method CONTEXT_HOLDER = method(SYSTEM + "ChunkLoadingContext", "holder");
        private static final Method HOLDER_KEY = method(SCHEDULER + "ItemHolder", "getKey");
        private static final Method HOLDER_ITEM = method(SCHEDULER + "ItemHolder", "getItem");
        private static final Method HOLDER_OPEN = method(SCHEDULER + "ItemHolder", "isOpen");
        private static final Method HOLDER_FLAGS = method(SCHEDULER + "ItemHolder", "getFlags");
        private static final Field HOLDER_ACTION = field(SCHEDULER + "ItemHolder", "runningAction");
        private static final Method STATE_CHUNK = method(SYSTEM + "ChunkState", "chunk");
        private static final Method STATE_REACHED = method(SYSTEM + "ChunkState", "reachedStatus");
        private static final Method MAP_SYSTEM = method(SYSTEM + "ducks.IChunkSystemAccess", "c2me$getTheChunkSystem");
        private static final Field MAP_LEVEL = field(ChunkMap.class.getName(), "level");
        private static final Field ITEMS = field(SCHEDULER + "StatusAdvancingScheduler", "items");
        private static final Field ITEMS_LOCK = field(SCHEDULER + "StatusAdvancingScheduler", "itemsLock");
        private static final Method LEFT = method(EITHER, "left");
        private static final Method RIGHT = method(EITHER, "right");
    }

    public static Owner owner(Object context) {
        var holder = call(Bindings.CONTEXT_HOLDER, context);
        var map = call(Bindings.CONTEXT_MAP, context);
        var level = (ServerLevel) get(Bindings.MAP_LEVEL, map);
        var observed = observe(holder);
        return new Owner(level, (ChunkPos) call(Bindings.HOLDER_KEY, holder), holder, observed.chunk(), observed.reached(),
                ((int) call(Bindings.HOLDER_FLAGS, holder) & 2) != 0);
    }

    static Observation at(ServerLevel level, ChunkPos pos) {
        var scheduler = call(Bindings.MAP_SYSTEM, level.getChunkSource().chunkMap);
        var lock = (StampedLock) get(Bindings.ITEMS_LOCK, scheduler);
        long stamp = lock.tryReadLock();
        if (stamp == 0) {
            throw new IllegalStateException("C2ME scheduler inventory is changing");
        }
        try {
            var holder = ((Map<?, ?>) get(Bindings.ITEMS, scheduler)).get(pos);
            return holder == null ? null : observe(holder);
        } finally {
            lock.unlockRead(stamp);
        }
    }

    record LocatedHolder(ChunkPos position, Observation observation) {}

    record Inventory(List<LocatedHolder> holders, StampedLock lock, long stamp) {
        void requireUnchanged() {
            if (!lock.validate(stamp)) {
                throw new IllegalStateException("C2ME holder inventory changed during the cut");
            }
        }
    }

    static Inventory inventory(ServerLevel level, int limit, long deadline) {
        NativeCutDeadline.require(deadline, "C2ME holder inventory");
        var scheduler = call(Bindings.MAP_SYSTEM, level.getChunkSource().chunkMap);
        var lock = (StampedLock) get(Bindings.ITEMS_LOCK, scheduler);
        long stamp = lock.tryReadLock();
        if (stamp == 0) {
            throw new IllegalStateException("C2ME scheduler inventory is changing");
        }
        try {
            var items = (Map<?, ?>) get(Bindings.ITEMS, scheduler);
            if (items.size() > limit) {
                throw new IllegalStateException("C2ME holder inventory exceeds the snapshot limit");
            }
            var result = new ArrayList<LocatedHolder>(items.size());
            for (var entry : items.entrySet()) {
                if ((result.size() & 63) == 0) {
                    NativeCutDeadline.require(deadline, "C2ME holder inventory");
                }
                var pos = (ChunkPos) entry.getKey();
                var observation = observe(entry.getValue());
                if (!pos.equals(call(Bindings.HOLDER_KEY, observation.holder()))) {
                    throw new IllegalStateException("C2ME holder belongs to another coordinate: " + pos);
                }
                result.add(new LocatedHolder(pos, observation));
            }
            NativeCutDeadline.require(deadline, "C2ME holder inventory");
            return new Inventory(result, lock, stamp);
        } finally {
            lock.unlockRead(stamp);
        }
    }

    static Optional<?> left(Object either) {
        return (Optional<?>) call(Bindings.LEFT, either);
    }

    static Optional<?> right(Object either) {
        return (Optional<?>) call(Bindings.RIGHT, either);
    }

    private static Observation observe(Object holder) {
        var item = (AtomicReference<?>) call(Bindings.HOLDER_ITEM, holder);
        var state = item.get();
        ChunkAccess chunk = state == null ? null : (ChunkAccess) call(Bindings.STATE_CHUNK, state);
        if (chunk instanceof ImposterProtoChunk imposter) {
            chunk = imposter.getWrapped();
        }
        boolean changing = get(Bindings.HOLDER_ACTION, holder) != null || item.get() != state
                || !(boolean) call(Bindings.HOLDER_OPEN, holder);
        return new Observation(holder, chunk,
                state == null ? null : (ChunkStatus) call(Bindings.STATE_REACHED, state),
                changing, ((int) call(Bindings.HOLDER_FLAGS, holder) & 2) != 0);
    }

    private static Method method(String owner, String name) {
        try {
            return Class.forName(owner, false, FixedC2meAccess.class.getClassLoader()).getMethod(name);
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("C2ME binding failed for " + owner + "." + name, error);
        }
    }

    private static Field field(String owner, String name) {
        try {
            var result = Class.forName(owner, false, FixedC2meAccess.class.getClassLoader()).getDeclaredField(name);
            if (!result.trySetAccessible()) {
                throw new IllegalStateException("C2ME field is inaccessible: " + owner + "." + name);
            }
            return result;
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("C2ME binding failed for " + owner + "." + name, error);
        }
    }

    private static Object call(Method binding, Object owner) {
        try {
            return binding.invoke(owner);
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("C2ME binding failed for " + binding.getName(), error);
        }
    }

    private static Object get(Field binding, Object owner) {
        try {
            return binding.get(owner);
        } catch (IllegalAccessException error) {
            throw new IllegalStateException("C2ME binding failed for " + binding.getName(), error);
        }
    }
}
