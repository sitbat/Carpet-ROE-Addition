package dev.roe.carpet.addition.checkpoint.storage;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.metadata.ModOrigin;

/** Read-once release identity check for admission to the optional ORG mixins. */
public final class OrgRulesCompatibility {
    private static final String VERSION = "1.46.0";
    private static final String SHA256 = "ca73c2808939ecb4fc95d68027f78911f69dcd7a69a5d04a177ee1bfe7d6928a";
    private static volatile boolean verified;

    private OrgRulesCompatibility() {}

    public static boolean verified() {
        return verified;
    }

    public static synchronized void requireSupported() throws IOException {
        if (verified) {
            return;
        }
        FabricLoader loader = FabricLoader.getInstance();
        var game = loader.getModContainer("minecraft")
                .orElseThrow(() -> new IOException("Minecraft version is unknown"));
        var org = loader.getModContainer("carpet-org-addition")
                .orElseThrow(() -> new IOException("Carpet ORG Addition is not present"));
        var origin = org.getOrigin();
        if (!"26.3".equals(game.getMetadata().getVersion().getFriendlyString())
                || !VERSION.equals(org.getMetadata().getVersion().getFriendlyString())
                || origin.getKind() != ModOrigin.Kind.PATH || origin.getPaths().size() != 1) {
            throw new IOException("Unverified Minecraft/ORG release identity");
        }
        var jar = origin.getPaths().getFirst();
        if (!Files.isRegularFile(jar)) {
            throw new IOException("ORG release is not a JAR file");
        }
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("SHA-256 is unavailable", error);
        }
        try (var input = new DigestInputStream(Files.newInputStream(jar), digest)) {
            input.transferTo(OutputStream.nullOutputStream());
        }
        if (!HexFormat.of().formatHex(digest.digest()).equals(SHA256)) {
            throw new IOException("ORG release hash differs from the verified JAR");
        }
        verified = true;
    }
}
