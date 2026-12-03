package dev.roe.carpet.addition.mixin.storagecarpet;

import carpet.api.settings.CarpetRule;
import dev.roe.carpet.addition.checkpoint.storage.CarpetWorldFiles;
import dev.roe.carpet.addition.checkpoint.storage.FixedC2meBaseline;
import dev.roe.carpet.addition.checkpoint.storage.NativeConfigRecording;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.util.Arrays;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.storage.LevelResource;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Pseudo
@Mixin(targets = "carpet.api.settings.SettingsManager", remap = false)
abstract class CarpetSettingsOwnerMixin implements CarpetWorldFiles.SettingsOwner {
    @Shadow private MinecraftServer server;

    @Shadow
    private Path getFile() {
        throw new AssertionError();
    }

    @Unique private NativeConfigRecording roe$read;
    @Unique private NativeConfigRecording roe$write;
    @Unique private Path roe$proofPath;
    @Unique private MinecraftServer roe$provenServer;
    @Unique private CarpetWorldFiles.ConfigVersion roe$proof;
    @Unique private volatile boolean roe$offThread;

    @Redirect(method = "readSettingsFromConf", at = @At(value = "INVOKE",
            target = "Ljava/nio/file/Files;newBufferedReader(Ljava/nio/file/Path;)Ljava/io/BufferedReader;"))
    private BufferedReader roe$recordNativeRead(Path path) throws IOException {
        if (!roe$isTracked(path)) {
            return Files.newBufferedReader(path);
        }
        if (!server.isSameThread()) {
            roe$offThread = true;
            CarpetWorldFiles.unverified("an off-thread Carpet config read began");
            return Files.newBufferedReader(path);
        }
        roe$proof = null;
        roe$read = null;
        var recording = new NativeConfigRecording();
        try {
            var reader = recording.openReader(path);
            if (Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                roe$read = recording;
            } else {
                CarpetWorldFiles.unverified("Carpet config is not a plain file");
            }
            return reader;
        } catch (NoSuchFileException missing) {
            if (Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) {
                roe$finishProof(new CarpetWorldFiles.ConfigVersion(null));
            } else {
                CarpetWorldFiles.unverified("a Carpet config read lost its source");
            }
            throw missing;
        } catch (IOException error) {
            CarpetWorldFiles.unverified("a native Carpet config read failed");
            throw error;
        }
    }

    @Inject(method = "readSettingsFromConf", at = @At(value = "RETURN", ordinal = 0))
    private void roe$finishNativeRead(Path path, CallbackInfoReturnable<?> info) {
        if (roe$isTracked(path) && server.isSameThread() && roe$read != null) {
            var result = roe$read.freeze();
            roe$finishProof(result);
            if (result == null) {
                CarpetWorldFiles.unverified("Carpet config read exceeded its byte limit");
            }
            roe$read = null;
        }
    }

    @Inject(method = "readSettingsFromConf", at = @At(value = "RETURN", ordinal = 3))
    private void roe$failNativeRead(Path path, CallbackInfoReturnable<?> info) {
        if (roe$isTracked(path)) {
            CarpetWorldFiles.unverified("native Carpet config parsing failed");
            roe$read = null;
        }
    }

    @Inject(method = "notifyRuleChanged", at = @At("HEAD"))
    private void roe$observeNativeRuleChange(CommandSourceStack source, CarpetRule<?> rule, String input,
                                             CallbackInfo info) {
        CarpetWorldFiles.observeCrystalCarpetRule(rule);
    }

    @Redirect(method = "writeSettingsToConf", at = @At(value = "INVOKE",
            target = "Ljava/nio/file/Files;newBufferedWriter(Ljava/nio/file/Path;[Ljava/nio/file/OpenOption;)Ljava/io/BufferedWriter;"))
    private BufferedWriter roe$recordNativeWrite(Path path, OpenOption[] options) throws IOException {
        if (!roe$isTracked(path)) {
            return Files.newBufferedWriter(path, options);
        }
        if (!server.isSameThread()) {
            roe$offThread = true;
            CarpetWorldFiles.unverified("an off-thread Carpet config write began");
            return Files.newBufferedWriter(path, options);
        }
        roe$proof = null;
        roe$write = null;
        var recording = new NativeConfigRecording();
        try {
            var writer = recording.openWriter(path, options);
            if (Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                roe$write = recording;
            } else {
                CarpetWorldFiles.unverified("Carpet config write did not resolve a plain file");
            }
            return writer;
        } catch (IOException error) {
            CarpetWorldFiles.unverified("a native Carpet config write failed");
            throw error;
        }
    }

    @Inject(method = "writeSettingsToConf", at = @At(value = "INVOKE",
            target = "Ljava/io/BufferedWriter;close()V", ordinal = 0, shift = At.Shift.AFTER))
    private void roe$finishNativeWrite(CallbackInfo info) {
        if (server != null && server.isSameThread() && roe$write != null) {
            var result = roe$write.freeze();
            roe$finishProof(result);
            if (result == null) {
                CarpetWorldFiles.unverified("Carpet config write exceeded its byte limit");
            }
            roe$write = null;
        }
    }

    @Inject(method = "writeSettingsToConf", at = @At(value = "INVOKE",
            target = "Lorg/slf4j/Logger;error(Ljava/lang/String;Ljava/lang/Throwable;)V"))
    private void roe$failNativeWrite(CallbackInfo info) {
        if (roe$serverTracked()) {
            roe$proof = null;
            roe$write = null;
            CarpetWorldFiles.unverified("native Carpet config writing failed");
        }
    }

    @Override
    public final CarpetWorldFiles.ConfigVersion roe$configVersion(MinecraftServer expected, Path relativePath)
            throws IOException {
        if (!expected.isSameThread() || expected != server || expected != roe$provenServer || roe$proof == null
                || roe$offThread || !roe$absolute(expected.getWorldPath(LevelResource.ROOT).resolve(relativePath))
                        .equals(roe$proofPath)) {
            throw new IOException("No verified native Carpet config: " + relativePath);
        }
        return roe$proof;
    }

    @Override
    public final void roe$acceptConfigMigration(Path source, byte[] prior, byte[] result) throws IOException {
        if (prior == null || result == null
                || prior.length > NativeConfigRecording.MAX_FILE_BYTES || result.length > NativeConfigRecording.MAX_FILE_BYTES
                || !roe$isTracked(source) || !server.isSameThread()
                || roe$proof == null || roe$provenServer != server
                || !roe$absolute(source).equals(roe$proofPath)) {
            throw new IOException("Carpet config migration lacks matching native path and startup proof");
        }
        var previous = roe$proof.bytes();
        if (Arrays.equals(previous, result)) {
            return;
        }
        if (!Arrays.equals(previous, prior)) {
            throw new IOException("Carpet config migration does not match its witnessed native predecessor");
        }
        StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(result));
        roe$finishProof(new CarpetWorldFiles.ConfigVersion(result));
    }

    @Unique
    private boolean roe$isTracked(Path path) {
        return roe$serverTracked() && roe$absolute(path).equals(roe$absolute(getFile()));
    }

    @Unique
    private boolean roe$serverTracked() {
        // Carpet applies its startup rules before the Minecraft loadLevel owner attaches.
        return server != null && server.isDedicatedServer() && FixedC2meBaseline.enabled()
                && CarpetWorldFiles.supportedJar();
    }

    @Unique
    private void roe$finishProof(CarpetWorldFiles.ConfigVersion proof) {
        roe$proof = proof;
        roe$provenServer = server;
        roe$proofPath = roe$absolute(getFile());
    }

    @Unique
    private static Path roe$absolute(Path path) {
        return path.toAbsolutePath().normalize();
    }
}
