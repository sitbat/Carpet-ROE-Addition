package dev.roe.carpet.addition.checkpoint.storage;

import java.io.IOException;
import java.lang.reflect.Field;
import java.util.Map;
import java.util.Set;
import net.minecraft.server.MinecraftServer;

/** The last native file version is selectable only while the live tag index agrees with it. */
final class AmsLocationTagsGuard {
    private AmsLocationTagsGuard() {}

    private static final class Bindings {
        private static final Field OWNER = field("server");
        private static final Field AVAILABLE = field("available");
        private static final Field DIRTY = field("dirty");
        private static final Field PENDING = field("PENDING");
    }

    static void requireQuiescent(MinecraftServer server) throws IOException {
        try {
            if (Bindings.OWNER.get(null) != server || !Bindings.AVAILABLE.getBoolean(null)
                    || Bindings.DIRTY.getBoolean(null)) {
                throw new IOException("AMS native location tags have unavailable or uncommitted state");
            }
            if (!(Bindings.PENDING.get(null) instanceof Map<?, ?> pending)
                    || pending.values().stream().anyMatch(value -> !(value instanceof Set<?> tasks) || !tasks.isEmpty())) {
                throw new IOException("AMS location tag chunk scans are still pending");
            }
        } catch (ReflectiveOperationException | LinkageError | RuntimeException error) {
            throw new IOException("AMS native location tag state cannot be verified", error);
        }
    }

    private static Field field(String name) {
        try {
            var owner = Class.forName("carpetamsaddition.helpers.rule.commandLocationTag.LocationTagManager");
            var field = owner.getDeclaredField(name);
            if (!field.trySetAccessible()) {
                throw new IllegalAccessException(name);
            }
            return field;
        } catch (ReflectiveOperationException error) {
            throw new ExceptionInInitializerError(error);
        }
    }
}
