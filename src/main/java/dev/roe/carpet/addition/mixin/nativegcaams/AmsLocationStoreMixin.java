package dev.roe.carpet.addition.mixin.nativegcaams;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.roe.carpet.addition.checkpoint.storage.GcaAmsOwners;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Pseudo
@Mixin(targets = "carpetamsaddition.config.rule.commandLocationTag.LocationTagConfigStore", remap = false)
abstract class AmsLocationStoreMixin {
    @Shadow(remap = false) @Final private Path path;
    @Unique private GcaAmsOwners.NativeOperation roe$version;
    @Unique private byte[] roe$raw;
    @Unique private boolean roe$absent;

    @Inject(method = "load", at = @At("HEAD"))
    private void roe$loading(CallbackInfoReturnable<?> callback) {
        roe$begin();
    }

    @WrapOperation(method = "load", at = @At(value = "INVOKE",
            target = "Ljava/nio/file/Files;exists(Ljava/nio/file/Path;[Ljava/nio/file/LinkOption;)Z"))
    private boolean roe$exists(Path file, LinkOption[] options, Operation<Boolean> original) {
        boolean present = original.call(file, options);
        roe$absent = !present && roe$version != null && Files.notExists(file, LinkOption.NOFOLLOW_LINKS);
        return present;
    }

    @WrapOperation(method = "load", at = @At(value = "INVOKE",
            target = "Ljava/nio/file/Files;readAllBytes(Ljava/nio/file/Path;)[B"))
    private byte[] roe$read(Path file, Operation<byte[]> original) {
        var bytes = original.call(file);
        if (roe$version != null && Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            roe$raw = bytes;
        }
        return bytes;
    }

    @Inject(method = "load", at = @At("RETURN"))
    private void roe$decoded(CallbackInfoReturnable<?> callback) {
        roe$finish(roe$absent || roe$raw != null);
    }

    @Inject(method = "save", at = @At("HEAD"))
    private void roe$saving(CallbackInfo callback) {
        roe$begin();
    }

    @WrapOperation(method = "save", at = @At(value = "INVOKE",
            target = "Ljava/nio/file/Files;write(Ljava/nio/file/Path;[B[Ljava/nio/file/OpenOption;)Ljava/nio/file/Path;"))
    private Path roe$tempWrite(Path file, byte[] bytes, OpenOption[] options, Operation<Path> original) throws IOException {
        var written = original.call(file, bytes, options);
        if (roe$version != null) {
            roe$raw = bytes;
        }
        return written;
    }

    @Inject(method = "save", at = @At("RETURN"))
    private void roe$committed(CallbackInfo callback) {
        roe$finish(roe$raw != null && Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS));
    }

    @Unique
    private void roe$begin() {
        // If the preceding native call threw before publishing a result, keep that failure.
        if (roe$version != null) {
            roe$version.fail();
        }
        roe$version = GcaAmsOwners.beginAms(path);
        roe$raw = null;
        roe$absent = false;
    }

    @Unique
    private void roe$finish(boolean committed) {
        var version = roe$version;
        roe$version = null;
        if (version != null) {
            if (committed) {
                version.completeAms(roe$raw);
            } else {
                version.fail();
            }
        }
        roe$raw = null;
    }
}
