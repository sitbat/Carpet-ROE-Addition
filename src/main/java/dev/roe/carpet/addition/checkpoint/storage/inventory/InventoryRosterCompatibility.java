package dev.roe.carpet.addition.checkpoint.storage.inventory;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.metadata.ModOrigin;

public final class InventoryRosterCompatibility {
    public static final String MOD_ID = "command-gui-inventory-sync";
    private static final String VERSION = "1.0.2+mc26.3.port44.0";
    private static final String SHA256 = "054a4a0ee835ca943940ba6d9e78218ac0bd10af937f0d02da321264e42e87f9";
    private static boolean verified;

    private InventoryRosterCompatibility() {}

    private static final class Checked {
        static final boolean SUPPORTED = check();

        private static boolean check() {
            try {
                requireSupported();
                return true;
            } catch (IOException unavailable) {
                return false;
            }
        }
    }

    public static boolean embeddedOwner() {
        return !FabricLoader.getInstance().isModLoaded(MOD_ID);
    }

    public static boolean supported() {
        return Checked.SUPPORTED;
    }

    public static synchronized void requireSupported() throws IOException {
        if (verified) {
            return;
        }
        FabricLoader loader = FabricLoader.getInstance();
        var game = loader.getModContainer("minecraft")
                .orElseThrow(() -> new IOException("Minecraft version is unknown"));
        var mod = loader.getModContainer(MOD_ID)
                .orElseThrow(() -> new IOException("Command-GUI Inventory Sync is not installed"));
        var origin = mod.getOrigin();
        if (!"26.3".equals(game.getMetadata().getVersion().getFriendlyString())
                || !VERSION.equals(mod.getMetadata().getVersion().getFriendlyString())
                || origin.getKind() != ModOrigin.Kind.PATH || origin.getPaths().size() != 1) {
            throw new IOException("Unverified Inventory Sync release identity");
        }
        var jar = origin.getPaths().getFirst();
        if (!Files.isRegularFile(jar)) {
            throw new IOException("Inventory Sync release is not a JAR file");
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
            throw new IOException("Inventory Sync JAR differs from the verified release");
        }
        verified = true;
    }
}
