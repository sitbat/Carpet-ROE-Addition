package dev.roe.carpet.addition.checkpoint.storage;

import java.io.IOException;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import net.fabricmc.loader.api.FabricLoader;
import org.slf4j.LoggerFactory;

/** Evaluated once at startup before applying the binary-specific mixins. */
public final class FixedC2meDistribution {
    public static final String ENABLE = "carpet.roe.checkpoint.fixedC2meTerrain";
    private static final String NATIVE_BACKUP = "carpet.roe.onlineCheckpoint.fixedC2me";
    public static final String VERSION = "0.4.2-alpha.0.116+26.3";
    public static final String SHA256 = "88cff282ab4be1aa9ad23c4faeb367d84891211baed48d92a18b335823077990";
    private static final String LUX_ID = "scalablelux";
    private static final String LUX_SHA256 = "e9137a04fdefca4fd1f4740ab3dc6194b5ea7c15456c6691376b910053853a29";

    private FixedC2meDistribution() {}

    private static final class Attested {
        private static final boolean MATCHES = inspect();
    }

    private static final class Lux {
        private static final boolean MATCHES = FabricLoader.getInstance().getModContainer(LUX_ID)
                .map(mod -> verifyJar(mod, LUX_SHA256)).orElse(false);
    }

    public static boolean nativeBackupRequested() {
        return Boolean.getBoolean(NATIVE_BACKUP);
    }

    public static boolean enabled() {
        return (nativeBackupRequested() || Boolean.getBoolean(ENABLE)) && Attested.MATCHES;
    }

    public static boolean scalableLuxEnabled() {
        return enabled() && Lux.MATCHES;
    }

    public static boolean verifiedLighting() {
        return !FabricLoader.getInstance().isModLoaded(LUX_ID) || scalableLuxEnabled();
    }

    private static boolean inspect() {
        var mod = FabricLoader.getInstance().getModContainer("c2me").orElse(null);
        if (mod == null || !VERSION.equals(mod.getMetadata().getVersion().getFriendlyString())) {
            return false;
        }
        return FixedFabricAttachmentCut.verifiedDistribution() && verifyJar(mod, SHA256);
    }

    static boolean verifyJar(net.fabricmc.loader.api.ModContainer mod, String expectedSha) {
        String id = mod.getMetadata().getId();
        try {
            var origin = mod.getOrigin().getPaths();
            if (origin.size() != 1 || !Files.isRegularFile(origin.getFirst())) {
                throw new IOException(id + " origin is not a single JAR");
            }
            var digest = MessageDigest.getInstance("SHA-256");
            try (var stream = Files.newInputStream(origin.getFirst())) {
                byte[] buffer = new byte[65536];
                for (int size; (size = stream.read(buffer)) >= 0;) {
                    digest.update(buffer, 0, size);
                }
            }
            if (!expectedSha.equals(HexFormat.of().formatHex(digest.digest()))) {
                throw new IOException(id + " JAR hash differs");
            }
            return true;
        } catch (IOException | NoSuchAlgorithmException | RuntimeException error) {
            LoggerFactory.getLogger("Carpet ROE fixed C2ME").warn("Fixed adapter stays disabled", error);
            return false;
        }
    }
}
