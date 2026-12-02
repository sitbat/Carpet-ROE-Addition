package dev.roe.carpet.addition.peek;

import com.mojang.logging.LogUtils;
import java.lang.reflect.Method;
import java.util.function.Predicate;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.server.level.ServerPlayer;
import org.slf4j.Logger;

final class ServuxPreviewPermission {
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final Predicate<ServerPlayer> ALLOWED = resolve();

    private ServuxPreviewPermission() {}

    static boolean allows(ServerPlayer player) {
        return ALLOWED.test(player);
    }

    private static Predicate<ServerPlayer> resolve() {
        if (!FabricLoader.getInstance().isModLoaded("servux")) {
            return player -> true;
        }
        try {
            Class<?> provider = Class.forName("fi.dy.masa.servux.dataproviders.EntitiesDataProvider");
            Object instance = provider.getField("INSTANCE").get(null);
            Method isEnabled = provider.getMethod("isEnabled");
            Method hasPermission = provider.getMethod("hasPermission", ServerPlayer.class);
            if (!provider.isInstance(instance) || !"entity_data".equals(provider.getMethod("getName").invoke(instance))
                    || isEnabled.getReturnType() != boolean.class
                    || hasPermission.getReturnType() != boolean.class) {
                throw new ReflectiveOperationException("Unexpected Servux entity_data permission interface");
            }
            return new Provider(instance, isEnabled, hasPermission);
        } catch (ReflectiveOperationException | LinkageError | RuntimeException exception) {
            warn(exception);
            return player -> false;
        }
    }

    private static void warn(Throwable exception) {
        LOGGER.warn("Could not read Servux entity_data permissions. Carpet ROE Peek previews are disabled.", exception);
    }

    private static final class Provider implements Predicate<ServerPlayer> {
        private final Object instance;
        private final Method isEnabled;
        private final Method hasPermission;
        private boolean failed;

        private Provider(Object instance, Method isEnabled, Method hasPermission) {
            this.instance = instance;
            this.isEnabled = isEnabled;
            this.hasPermission = hasPermission;
        }

        @Override
        public boolean test(ServerPlayer player) {
            if (failed) {
                return false;
            }
            try {
                return (boolean) isEnabled.invoke(instance) && (boolean) hasPermission.invoke(instance, player);
            } catch (ReflectiveOperationException | LinkageError | RuntimeException exception) {
                failed = true;
                warn(exception);
                return false;
            }
        }
    }
}
