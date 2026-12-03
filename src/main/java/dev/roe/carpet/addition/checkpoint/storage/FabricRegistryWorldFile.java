package dev.roe.carpet.addition.checkpoint.storage;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Path;
import java.security.DigestOutputStream;
import java.util.HexFormat;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.metadata.ModOrigin;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.storage.LevelResource;

/** Attests Fabric's one-time registry identity write before the startup baseline is sealed. */
public final class FabricRegistryWorldFile {
    private static final String ID = "fabric-registry-sync-v0";
    private static final String VERSION = "8.0.5+1ca9f6365d";
    private static final String API = "fabric-api";
    private static final String API_SHA =
            "2612a078a5daa06d9a14cabad40fe66de36b8cb22ee8cdf346d5d9894478c392";
    static final Path FILE = Path.of("data", "fabric", "registry_entries.dat");
    private static final Path TEMP = FILE.resolveSibling("registry_entries.dat_tmp");
    private static volatile Witness startup;

    private enum Outcome { IN_PROGRESS, ABSENT, WRITTEN, FAILED }
    private record Witness(Path world, Outcome outcome, String digest) {}

    private FabricRegistryWorldFile() {}

    public static boolean wantsMixin() {
        return FixedC2meDistribution.nativeBackupRequested() && Distribution.VERIFIED;
    }

    private static class Distribution {
        static final boolean VERIFIED = verify();

        private static boolean verify() {
            var loader = FabricLoader.getInstance();
            var mod = loader.getModContainer(ID).orElse(null);
            if (mod == null) {
                return false;
            }
            var origin = mod.getOrigin();
            return VERSION.equals(mod.getMetadata().getVersion().getFriendlyString())
                    && origin.getKind() == ModOrigin.Kind.NESTED
                    && API.equals(origin.getParentModId())
                    && ("META-INF/jars/" + ID + "-" + VERSION + ".jar").equals(origin.getParentSubLocation())
                    && loader.getModContainer(API).map(api -> FixedC2meDistribution.verifyJar(api, API_SHA)).orElse(false);
        }
    }

    public static synchronized void begin(Path world) {
        startup = new Witness(absolute(world), startup == null ? Outcome.IN_PROGRESS : Outcome.FAILED, null);
    }

    public static synchronized void fail(Path world) {
        startup = new Witness(absolute(world), Outcome.FAILED, null);
    }

    public static synchronized void observeNativeContents(Path temporary, CompoundTag contents) {
        var witness = startup;
        if (witness == null || witness.outcome() != Outcome.IN_PROGRESS
                || !absolute(temporary).equals(witness.world().resolve(TEMP))) {
            return;
        }
        if (witness.digest() != null) {
            fail(witness.world());
            return;
        }
        // The native Path overload uses this same gzip writer. Hash its exact payload without reopening the live file.
        var digest = SealedWorldBaseline.sha256();
        try (var output = new DigestOutputStream(OutputStream.nullOutputStream(), digest)) {
            NbtIo.writeCompressed(contents, output);
        } catch (IOException | RuntimeException failure) {
            fail(witness.world());
            return;
        }
        startup = new Witness(witness.world(), Outcome.IN_PROGRESS, HexFormat.of().formatHex(digest.digest()));
    }

    public static synchronized void complete(Path world, boolean skipped) {
        Path root = absolute(world);
        if (startup == null || !root.equals(startup.world())) {
            fail(root);
        } else if (startup.outcome() == Outcome.IN_PROGRESS) {
            String digest = startup.digest();
            if (skipped != (digest == null)) {
                fail(root);
                return;
            }
            startup = new Witness(root, skipped ? Outcome.ABSENT : Outcome.WRITTEN, digest);
        }
    }

    static void verifyBaseline(MinecraftServer server, SealedWorldBaseline baseline) throws IOException {
        boolean installed = FabricLoader.getInstance().isModLoaded(ID);
        var witness = installed ? requireHealthy(server) : null;
        boolean sealedFile = baseline.filePaths().contains(FILE);
        if (baseline.containsPath(TEMP) || baseline.containsPath(FILE) != sealedFile) {
            throw new IOException("Fabric registry world-file publication is incomplete");
        }
        if (!installed) {
            if (sealedFile) {
                throw new IOException("The sealed Fabric registry file has no installed native owner");
            }
            return;
        }
        if ((witness.outcome() == Outcome.WRITTEN) != sealedFile) {
            throw new IOException("The native Fabric registry publication does not match the sealed world");
        }
        if (sealedFile) {
            baseline.requireFileDigest(FILE, witness.digest());
        }
    }

    static void requireSupported(MinecraftServer server) throws IOException {
        if (FabricLoader.getInstance().isModLoaded(ID)) {
            requireHealthy(server);
        }
    }

    static synchronized void detach(MinecraftServer server) {
        if (startup != null && absolute(server.getWorldPath(LevelResource.ROOT)).equals(startup.world())) {
            startup = null;
        }
    }

    private static Witness requireHealthy(MinecraftServer server) throws IOException {
        var witness = startup;
        if (!Distribution.VERIFIED || witness == null
                || !absolute(server.getWorldPath(LevelResource.ROOT)).equals(witness.world())
                || witness.outcome() != Outcome.WRITTEN && witness.outcome() != Outcome.ABSENT) {
            throw new IOException("The native Fabric registry world-file publication failed or was not observed");
        }
        return witness;
    }

    private static Path absolute(Path path) {
        return path.toAbsolutePath().normalize();
    }
}
