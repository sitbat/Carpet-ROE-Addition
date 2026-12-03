package dev.roe.carpet.addition.checkpoint.storage;

import java.io.IOException;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.ModContainer;

/** Read only during mixin discovery/startup, before native owners start producing versions. */
public final class GcaAmsDistribution {
    private static final String GCA_VERSION = "2.12.10-mc26.3+build.105";
    private static final String GCA_SHA256 = "28998e50b2f93dd052be120a585496aaabb74a15d014c08a607d96b8f82be51d";
    private static final String GCA_WRAPPER_SHA256 = "1f1bc29616cf461156900033e1ff82472a55ef7611a11576892b64867ecb3c06";
    private static final String AMS_SHA256 = "029b3398cf930b4a8e63ce0e367a86b7437f627e2a3697fbfd71a2ca74e92503";

    private GcaAmsDistribution() {}

    private static final class Profiles {
        private static final FabricLoader LOADER = FabricLoader.getInstance();
        private static final boolean HAS_GCA = LOADER.isModLoaded("gca") || LOADER.isModLoaded("gca_wrapper");
        private static final boolean HAS_AMS = LOADER.isModLoaded("carpet-ams-addition");
        private static final boolean GCA = LOADER.getModContainer("gca").filter(GcaAmsDistribution::verifiedGca).isPresent();
        private static final boolean AMS = LOADER.getModContainer("carpet-ams-addition")
                .filter(mod -> mod.getMetadata().getVersion().getFriendlyString().equals("26.4-beta.3")
                        && exactJar(mod, AMS_SHA256)).isPresent();
    }

    public static boolean verifiedGca() {
        return Profiles.GCA;
    }

    public static boolean verifiedAms() {
        return Profiles.AMS;
    }

    static boolean hasGca() {
        return Profiles.HAS_GCA;
    }

    static boolean hasAms() {
        return Profiles.HAS_AMS;
    }

    private static boolean verifiedGca(ModContainer mod) {
        if (!GCA_VERSION.equals(mod.getMetadata().getVersion().getFriendlyString())) {
            return false;
        }
        return mod.getContainingMod().map(wrapper ->
                wrapper.getMetadata().getId().equals("gca_wrapper") && exactJar(wrapper, GCA_WRAPPER_SHA256))
                .orElseGet(() -> exactJar(mod, GCA_SHA256));
    }

    private static boolean exactJar(ModContainer mod, String expected) {
        try {
            var paths = mod.getOrigin().getPaths();
            if (paths.size() != 1 || !Files.isRegularFile(paths.getFirst())) {
                return false;
            }
            var digest = MessageDigest.getInstance("SHA-256");
            try (var input = Files.newInputStream(paths.getFirst())) {
                byte[] data = new byte[65536];
                for (int size; (size = input.read(data)) != -1;) {
                    digest.update(data, 0, size);
                }
            }
            return expected.equals(HexFormat.of().formatHex(digest.digest()));
        } catch (IOException | NoSuchAlgorithmException | RuntimeException unexpected) {
            return false;
        }
    }
}
