package dev.roe.carpet.addition.checkpoint.storage;

import java.io.IOException;
import net.fabricmc.loader.api.FabricLoader;

/** Admission proof for the fixed CuO artifact's direct chunk-storage commands. */
public final class FixedCuoChunkCommands {
    private static final String ID = "carpet_cuo_addition";
    private static final String VERSION = "1.12.2";
    private static final String SHA256 = "59d7917624ab07ceeecf746fafec812d7c24da6def9884cce5e225a2f6886d26";
    private static volatile boolean registrationObserved;
    private static volatile boolean terrainBaselineInvalidated;

    private FixedCuoChunkCommands() {}

    private static class Distribution {
        static final boolean VERIFIED = FabricLoader.getInstance().getModContainer(ID)
                .filter(mod -> mod.getContainingMod().isEmpty())
                .filter(mod -> VERSION.equals(mod.getMetadata().getVersion().getFriendlyString()))
                .map(mod -> FixedC2meDistribution.verifyJar(mod, SHA256)).orElse(false);
    }

    public static boolean verifiedDistribution() {
        return Distribution.VERIFIED;
    }

    public static boolean onlineGuardActive() {
        return FixedC2meDistribution.nativeBackupRequested() && FixedC2meDistribution.enabled();
    }

    public static void onGuardedRegistration() {
        registrationObserved = true;
    }

    public static boolean ownsOptionalModule(String id) {
        return ID.equals(id) && verifiedDistribution() && registrationObserved && onlineGuardActive();
    }

    /** The original CuO operation stays native. This JVM's sealed terrain baseline may now be obsolete. */
    public static void beforeDirectMutation() {
        if (onlineGuardActive()) {
            terrainBaselineInvalidated = true;
        }
    }

    /** Used by both first admission and the last publication check, including after a lease closes. */
    public static void requireHealthy() throws IOException {
        if (terrainBaselineInvalidated) {
            throw new IOException("Carpet CuO modified chunk storage directly. Restart the server normally before creating another online backup.");
        }
    }
}
