package dev.roe.carpet.addition.checkpoint.storage;

import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.Collection;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.metadata.ModOrigin;
import net.minecraft.server.MinecraftServer;

/** Admits only the exact empty, uncompressed Arcade dimension-extension record. */
final class FixedArcadeEmptyLevelData {
    private static final String ARCADE_ID = "arcade-extensions";
    private static final String ARCADE_VERSION = "0.14.0-beta.22";
    private static final String PARENT_ID = "server-replay";
    private static final String PARENT_VERSION = "3.6.0+26.3";
    private static final String PARENT_SHA256 = "a19f17890a53e94164ff5d48c630ddf5c96cfdd5e584867fb830799c7cd92f49";
    private static final String EMPTY_SHA256 = "075de2b906dbd7066da008cab735bee896370154603579a50122f9b88545bd45";
    private static final Path SUFFIX = Path.of("data", "arcade", "extension_data.dat");

    private FixedArcadeEmptyLevelData() {}

    static boolean owns(Path path) {
        return path.getNameCount() >= 6 && "dimensions".equals(path.getName(0).toString()) && path.endsWith(SUFFIX);
    }

    static void verifyStartup() throws IOException {
        if (FabricLoader.getInstance().isModLoaded(ARCADE_ID)) {
            requireDistribution();
            if (Binding.ACCESS == null) {
                throw new IOException("The reviewed Arcade ExtensionHolder ABI is unavailable");
            }
        }
    }

    static void verifyBaseline(SealedWorldBaseline baseline, Path path) throws IOException {
        requireDistribution();
        baseline.requireExactFile(path, 4L, EMPTY_SHA256, "The sealed world contains nonempty or unknown Arcade extension data");
    }

    static void atCut(MinecraftServer server, long deadline) throws IOException {
        if (!FabricLoader.getInstance().isModLoaded(ARCADE_ID)) {
            return;
        }
        requireDistribution();
        if (!server.isSameThread()) {
            throw new IOException("The Arcade extension check must run at the simulation boundary");
        }
        try {
            Access access = Binding.ACCESS;
            if (access == null) {
                throw new IOException("The reviewed Arcade ExtensionHolder ABI is unavailable");
            }
            for (var level : server.getAllLevels()) {
                NativeCutDeadline.require(deadline, "Arcade dimension extension state");
                if (!access.holder().isInstance(level)) {
                    throw new IOException("The reviewed Arcade extension holder was not applied: " + level.dimension().identifier());
                }
                var held = (Collection<?>) access.all().invoke(null, level);
                if (held == null || held.size() > 128) {
                    throw new IOException("The Arcade extension collection is unavailable or exceeds the capture limit");
                }
                for (Object extension : held) {
                    if (extension == null || access.serializable().isInstance(extension)) {
                        throw new IOException("Arcade has an unowned persistent extension: " + level.dimension().identifier());
                    }
                }
            }
            NativeCutDeadline.require(deadline, "Arcade dimension extension state");
        } catch (ReflectiveOperationException | RuntimeException failure) {
            throw new IOException("Unable to verify live Arcade extension state", failure);
        }
    }

    static void requireDistribution() throws IOException {
        if (!Distribution.VERIFIED) {
            throw new IOException("The Arcade dimension-extension owner requires the fixed ServerReplay nested artifact");
        }
    }

    private static class Distribution {
        static final boolean VERIFIED = verify();

        private static boolean verify() {
            var loader = FabricLoader.getInstance();
            var arcade = loader.getModContainer(ARCADE_ID).orElse(null);
            var replay = loader.getModContainer(PARENT_ID).orElse(null);
            if (arcade == null || replay == null || replay.getContainingMod().isPresent()) {
                return false;
            }
            var origin = arcade.getOrigin();
            return ARCADE_VERSION.equals(arcade.getMetadata().getVersion().getFriendlyString())
                    && PARENT_VERSION.equals(replay.getMetadata().getVersion().getFriendlyString())
                    && origin.getKind() == ModOrigin.Kind.NESTED && PARENT_ID.equals(origin.getParentModId())
                    && ("META-INF/jars/arcade-extensions-" + ARCADE_VERSION + "+26.3.jar").equals(origin.getParentSubLocation())
                    && FixedC2meDistribution.verifyJar(replay, PARENT_SHA256);
        }
    }

    private static class Binding {
        static final Access ACCESS = bind();

        private static Access bind() {
            try {
                Class<?> holder = Class.forName("net.casual.arcade.extensions.ExtensionHolder");
                Class<?> serializable = Class.forName("net.casual.arcade.extensions.SerializableExtension");
                return new Access(holder, serializable, holder.getMethod("all", holder));
            } catch (ReflectiveOperationException | LinkageError failure) {
                return null;
            }
        }
    }

    private record Access(Class<?> holder, Class<?> serializable, Method all) {}
}
