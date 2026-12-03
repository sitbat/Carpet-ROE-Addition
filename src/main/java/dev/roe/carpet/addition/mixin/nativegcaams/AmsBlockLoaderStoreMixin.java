package dev.roe.carpet.addition.mixin.nativegcaams;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.roe.carpet.addition.checkpoint.storage.GcaAmsOwners;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import net.minecraft.server.MinecraftServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Pseudo
@Mixin(targets = "carpetamsaddition.config.rule.blockChunkLoader.BlockLoaderConfigStore", remap = false)
abstract class AmsBlockLoaderStoreMixin {
    @Shadow(remap = false) private static Path path;
    @Unique private static GcaAmsOwners.NativeOperation roe$load;
    @Unique private static GcaAmsOwners.NativeOperation roe$commit;
    @Unique private static byte[] roe$accepted;

    @WrapOperation(method = "loadFromJson", at = @At(value = "INVOKE",
            target = "Ljava/nio/file/Files;exists(Ljava/nio/file/Path;[Ljava/nio/file/LinkOption;)Z"))
    private static boolean roe$beginLoad(Path file, LinkOption[] options, Operation<Boolean> original) {
        roe$load = GcaAmsOwners.beginAms(file);
        roe$accepted = null;
        boolean exists = original.call(file, options);
        if (!exists && roe$load != null) {
            if (Files.notExists(file, LinkOption.NOFOLLOW_LINKS)) {
                roe$load.completeAms(null);
            } else {
                roe$load.fail();
            }
            roe$load = null;
        }
        return exists;
    }

    @WrapOperation(method = "loadFromJson", at = @At(value = "INVOKE",
            target = "Ljava/nio/file/Files;readAllBytes(Ljava/nio/file/Path;)[B"))
    private static byte[] roe$watchRead(Path file, Operation<byte[]> original) {
        var bytes = original.call(file);
        if (roe$load != null && Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            roe$accepted = bytes;
        }
        return bytes;
    }

    @Inject(method = "loadFromJson", at = @At(value = "INVOKE", shift = At.Shift.AFTER,
            target = "Ljava/util/Map;putAll(Ljava/util/Map;)V"))
    private static void roe$nativeDecodeAccepted(MinecraftServer server, CallbackInfo callback) {
        if (roe$load != null && roe$accepted != null) {
            roe$load.completeAms(roe$accepted);
            roe$load = null;
        }
    }

    @Inject(method = "loadFromJson", at = @At("RETURN"))
    private static void roe$loadReturned(MinecraftServer server, CallbackInfo callback) {
        if (roe$load != null) {
            roe$load.fail();
            roe$load = null;
        }
        roe$accepted = null;
    }

    @Inject(method = "commit", at = @At("HEAD"))
    private static void roe$beforeCommit(CallbackInfo callback) {
        roe$commit = path == null ? null : GcaAmsOwners.beginAms(path);
        roe$accepted = null;
    }

    @WrapOperation(method = "commit", at = @At(value = "INVOKE",
            target = "Ljava/nio/file/Files;write(Ljava/nio/file/Path;[B[Ljava/nio/file/OpenOption;)Ljava/nio/file/Path;"))
    private static Path roe$write(Path file, byte[] bytes, OpenOption[] options, Operation<Path> original)
            throws IOException {
        try {
            Path written = original.call(file, bytes, options);
            if (roe$commit != null && Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                roe$accepted = bytes;
            }
            return written;
        } catch (Throwable failure) {
            if (roe$commit != null) {
                roe$commit.fail();
                roe$commit = null;
            }
            throw failure;
        }
    }

    @Inject(method = "commit", at = @At("RETURN"))
    private static void roe$commitReturned(CallbackInfo callback) {
        if (roe$commit != null) {
            if (roe$accepted == null) {
                roe$commit.fail();
            } else {
                roe$commit.completeAms(roe$accepted);
            }
            roe$commit = null;
        }
        roe$accepted = null;
    }
}
