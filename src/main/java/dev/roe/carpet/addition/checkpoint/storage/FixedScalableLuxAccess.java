package dev.roe.carpet.addition.checkpoint.storage;

import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Map;
import java.util.concurrent.locks.StampedLock;
import net.minecraft.server.level.ServerLevel;

/** Reads the pending propagation frontier of the fingerprinted ScalableLux implementation. */
final class FixedScalableLuxAccess {
    private static final String LIGHT = "ca.spottedleaf.starlight.common.light.";

    private FixedScalableLuxAccess() {}

    private static final class Bindings {
        private static final String CONCURRENT_QUEUE = LIGHT + "StarLightInterface$ConcurrentLightQueue";
        private static final String ENGINE = LIGHT + "vanillainterface.ThreadedLevelLightEngineVanillaInterface";
        private static final Method GET_LIGHT_ENGINE = method(ENGINE, "scalablelux$getLightEngine");
        private static final Field LIGHT_QUEUE = field(LIGHT + "StarLightInterface", "lightQueue");
        private static final Field TASKS_LOCK = field(CONCURRENT_QUEUE, "tasksLock");
        private static final Field CHUNK_TASKS = field(CONCURRENT_QUEUE, "chunkTasks");
    }

    static void requireDrained(ServerLevel level) throws IOException {
        if (!FixedC2meDistribution.scalableLuxEnabled()) {
            return;
        }
        try {
            var engine = level.getChunkSource().getLightEngine();
            if (engine.getClass() != Bindings.GET_LIGHT_ENGINE.getDeclaringClass()) {
                throw new IOException("An unexpected light engine owns " + level.dimension().identifier());
            }
            var adapter = Bindings.GET_LIGHT_ENGINE.invoke(engine);
            var queue = Bindings.LIGHT_QUEUE.get(adapter);
            if (queue == null || queue.getClass() != Bindings.TASKS_LOCK.getDeclaringClass()) {
                throw new IOException("An unexpected propagation queue owns " + level.dimension().identifier());
            }
            var lock = (StampedLock) Bindings.TASKS_LOCK.get(queue);
            long stamp = lock.tryReadLock();
            if (stamp == 0) {
                throw new IOException("ScalableLux propagation is being scheduled");
            }
            try {
                var pending = (Map<?, ?>) Bindings.CHUNK_TASKS.get(queue);
                if (!pending.isEmpty()) {
                    throw new IOException("ScalableLux has pending propagation in " + level.dimension().identifier());
                }
            } finally {
                lock.unlockRead(stamp);
            }
        } catch (ReflectiveOperationException | LinkageError failure) {
            throw new IOException("Could not inspect the ScalableLux propagation queue", failure);
        }
    }

    private static Method method(String owner, String name) {
        try {
            return Class.forName(owner, false, FixedScalableLuxAccess.class.getClassLoader()).getMethod(name);
        } catch (ReflectiveOperationException failure) {
            throw new ExceptionInInitializerError(failure);
        }
    }

    private static Field field(String owner, String name) {
        try {
            var field = Class.forName(owner, false, FixedScalableLuxAccess.class.getClassLoader()).getDeclaredField(name);
            if (!field.trySetAccessible()) {
                throw new IllegalStateException(owner + "." + name);
            }
            return field;
        } catch (ReflectiveOperationException failure) {
            throw new ExceptionInInitializerError(failure);
        }
    }
}
