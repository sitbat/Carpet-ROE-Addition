package dev.roe.carpet.addition.checkpoint.storage.xaero;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.metadata.ModOrigin;

/** Prelaunch package proof without loading any Minecraft classes. */
final class XaeroDistribution {
    private static final String MOD = "xaeroworldmap";
    private static final String VERSION = "1.47.2";
    private static final String SHA256 = "815fbfd7da1e0c3b6a7a05227b7b342c7857fe6ab0fe42f072e14f8dfc19e1f8";
    private static IOException rejection;
    private static boolean configured;

    private XaeroDistribution() {}

    static boolean installed() {
        return FabricLoader.getInstance().isModLoaded(MOD);
    }

    static synchronized boolean enableHooks() {
        if (!configured) {
            try {
                requirePinnedJar();
            } catch (IOException | RuntimeException failure) {
                rejection = new IOException("Xaero hook gate: " + failure.getMessage(), failure);
            }
            configured = true;
        }
        return rejection == null;
    }

    static synchronized void requireVerifiedHooks() throws IOException {
        if (!configured) {
            throw new IOException("the Xaero owner mixin configuration was not loaded");
        }
        if (rejection != null) {
            throw rejection;
        }
    }

    private static void requirePinnedJar() throws IOException {
        var container = FabricLoader.getInstance().getModContainer(MOD)
                .orElseThrow(() -> new IOException("mod is not installed"));
        var origin = container.getOrigin();
        if (!VERSION.equals(container.getMetadata().getVersion().getFriendlyString())
                || origin.getKind() != ModOrigin.Kind.PATH || origin.getPaths().size() != 1) {
            throw new IOException("unsupported mod version or package origin");
        }
        var path = origin.getPaths().getFirst();
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("unsupported mod package path");
        }
        try (var input = new DigestInputStream(Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS),
                MessageDigest.getInstance("SHA-256"))) {
            input.transferTo(OutputStream.nullOutputStream());
            if (!SHA256.equals(HexFormat.of().formatHex(input.getMessageDigest().digest()))) {
                throw new IOException("unsupported mod package hash");
            }
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }
}
