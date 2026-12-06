package dev.roe.carpet.addition.mixin.fixedorg;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.roe.carpet.addition.checkpoint.storage.OrgWorldFiles;
import java.io.File;
import java.nio.charset.Charset;
import java.nio.file.CopyOption;
import java.nio.file.Path;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(targets = "boat.carpetorgaddition.util.IOUtils", remap = false)
public abstract class OrgDurabilityIoMixin {
    @WrapMethod(method = "backupFile")
    private static void roe$observeRejectedCarpetBackup(File source, Operation<Void> original) {
        try {
            original.call(source);
        } catch (RuntimeException | Error failure) {
            OrgWorldFiles.carpetMigrationBackupFailed(source.toPath());
            throw failure;
        }
    }

    @Inject(method = "copyFile", at = {
            @At(value = "INVOKE", target = "Lorg/slf4j/Logger;warn(Ljava/lang/String;Ljava/lang/Throwable;)V"),
            @At(value = "INVOKE", target = "Lorg/slf4j/Logger;warn(Ljava/lang/String;Ljava/lang/Object;)V")
    }, require = 2)
    private static void roe$observeNativeCopyWarning(File source, File target, CallbackInfo callback) {
        OrgWorldFiles.carpetMigrationBackupFailed(source.toPath());
        OrgWorldFiles.nativePlayerBackupCopyFailed(target.toPath());
    }

    @WrapMethod(method = "write(Ljava/io/File;Ljava/lang/String;Ljava/nio/charset/Charset;)V")
    private static void roe$nativeWrite(File file, String value, Charset charset, Operation<Void> original) {
        try (var rewrite = OrgWorldFiles.beginCarpetMigrationRewrite(file.toPath(), value, charset);
                var mutation = OrgWorldFiles.begin(file.toPath(), "write")) {
            original.call(file, value, charset);
            mutation.succeeded();
            rewrite.succeeded();
        }
    }

    @WrapOperation(method = "backupFile", at = @At(value = "INVOKE",
            target = "Lboat/carpetorgaddition/util/IOUtils;copyFile(Ljava/io/File;Ljava/io/File;)V"))
    private static void roe$observeCarpetMigrationCopy(File source, File target, Operation<Void> original) {
        try (var copy = OrgWorldFiles.beginCarpetMigrationBackup(source.toPath(), target.toPath())) {
            original.call(source, target);
            if (copy != null) {
                copy.succeeded();
            }
        }
    }

    @WrapOperation(method = "renameFile",
            at = @At(value = "INVOKE",
                    target = "Ljava/nio/file/Files;move(Ljava/nio/file/Path;Ljava/nio/file/Path;[Ljava/nio/file/CopyOption;)Ljava/nio/file/Path;"))
    private static Path roe$nativeRename(Path source, Path target, CopyOption[] options, Operation<Path> original) {
        try (var from = OrgWorldFiles.begin(source, "rename source");
             var to = OrgWorldFiles.begin(target, "rename destination")) {
            Path result = original.call(source, target, options);
            from.deleted();
            to.succeeded();
            return result;
        }
    }

    @WrapOperation(method = "removeFileIfExists",
            at = @At(value = "INVOKE", target = "Ljava/nio/file/Files;deleteIfExists(Ljava/nio/file/Path;)Z"))
    private static boolean roe$nativeDeleteIfExists(Path path, Operation<Boolean> original) {
        try (var mutation = OrgWorldFiles.beginDeletion(path)) {
            boolean removed = original.call(path);
            // This Files method returns false for proven absence and throws on failure.
            mutation.deleted();
            return removed;
        }
    }

    @WrapOperation(method = "removeFile", at = @At(value = "INVOKE", target = "Ljava/io/File;delete()Z"))
    private static boolean roe$nativeDelete(File file, Operation<Boolean> original) {
        try (var mutation = OrgWorldFiles.beginDeletion(file.toPath())) {
            boolean removed = original.call(file);
            if (removed) {
                mutation.deleted();
            }
            return removed;
        }
    }

    @WrapMethod(method = "copyFile")
    private static void roe$nativeCopy(File source, File target, Operation<Void> original) {
        try (var mutation = OrgWorldFiles.begin(target.toPath(), "copy")) {
            original.call(source, target);
            mutation.succeeded();
        }
    }

    @WrapMethod(method = "readJson(Ljava/io/File;Ljava/lang/Class;)Ljava/lang/Object;")
    private static Object roe$nativeRead(File file, Class<?> type, Operation<Object> original) {
        try {
            return original.call(file, type);
        } catch (Throwable error) {
            OrgWorldFiles.nativeReadFailed(file.toPath());
            throw error;
        }
    }
}
