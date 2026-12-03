package dev.roe.carpet.addition.mixin.storagecarpet;

import carpet.script.Module;
import carpet.script.ScriptServer;
import carpet.script.argument.FileArgument;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.roe.carpet.addition.checkpoint.storage.CarpetWorldFiles;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.CopyOption;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.util.List;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.nbt.Tag;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(value = FileArgument.class, remap = false)
abstract class ScarpetNativeWriterMixin {
    @Unique private static final ThreadLocal<Path[]> roe$appendTarget = new ThreadLocal<>();

    @WrapMethod(method = "appendToTextFile")
    private boolean roe$observeScarpetText(Module module, List<String> values, Operation<Boolean> original) {
        var previous = roe$appendTarget.get();
        try (var mutation = CarpetWorldFiles.beginMutation("Scarpet text append")) {
            Path[] selected = new Path[1];
            roe$appendTarget.set(selected);
            boolean result = original.call(module, values);
            if (result && selected[0] != null) {
                mutation.success(selected[0]);
            } else if (!result && selected[0] == null) {
                mutation.success();
            }
            return result;
        } finally {
            if (previous == null) {
                roe$appendTarget.remove();
            } else {
                roe$appendTarget.set(previous);
            }
        }
    }

    @WrapOperation(method = "appendToTextFile", at = @At(value = "INVOKE",
            target = "Ljava/nio/file/Files;newOutputStream(Ljava/nio/file/Path;[Ljava/nio/file/OpenOption;)Ljava/io/OutputStream;"))
    private OutputStream roe$markAppendTarget(Path path, OpenOption[] options, Operation<OutputStream> original)
            throws IOException {
        var selected = roe$appendTarget.get();
        if (selected != null) {
            selected[0] = path;
        }
        return original.call(path, options);
    }

    @WrapMethod(method = "writeTagDisk")
    private static boolean roe$observeScarpetNbt(Tag data, Path path, boolean zip, Operation<Boolean> original) {
        try (var mutation = CarpetWorldFiles.beginMutation("Scarpet NBT write")) {
            boolean result = original.call(data, path, zip);
            if (result) {
                mutation.success(path);
            }
            return result;
        }
    }

    @WrapOperation(method = "dropExistingFile", at = @At(value = "INVOKE",
            target = "Ljava/nio/file/Files;deleteIfExists(Ljava/nio/file/Path;)Z"))
    private boolean roe$observeScarpetDelete(Path path, Operation<Boolean> original) throws IOException {
        try (var mutation = CarpetWorldFiles.beginMutation("Scarpet file deletion")) {
            boolean deleted = original.call(path);
            mutation.success(path);
            return deleted;
        }
    }

    @WrapMethod(method = "dropExistingFile")
    private boolean roe$reportEarlyDeleteFailure(Module module, Operation<Boolean> original) {
        try {
            return original.call(module);
        } catch (RuntimeException failure) {
            CarpetWorldFiles.unverified("native Scarpet file deletion failed");
            throw failure;
        }
    }

    @WrapMethod(method = "readTag")
    private static Tag roe$reportNativeNbtReadFailure(Path path, Operation<Tag> original) {
        try {
            return original.call(path);
        } catch (RuntimeException failure) {
            CarpetWorldFiles.unverified("native Scarpet NBT reading failed");
            throw failure;
        }
    }

    @Mixin(value = Module.class, remap = false)
    static abstract class ScriptData {
        @WrapMethod(method = "saveData")
        private static void roe$reportScriptSaveFailure(Module module, Tag data, ScriptServer server,
                                                        Operation<Void> original) {
            try {
                original.call(module, data, server);
            } catch (RuntimeException failure) {
                CarpetWorldFiles.unverified("native Scarpet app data saving failed");
                throw failure;
            }
        }

        @WrapOperation(method = "fromPath", at = @At(value = "INVOKE",
                target = "Ljava/nio/file/Files;readAllBytes(Ljava/nio/file/Path;)[B"))
        private static byte[] roe$verifyScriptSource(Path path, Operation<byte[]> original) throws IOException {
            try {
                var bytes = original.call(path);
                CarpetWorldFiles.verifyNativeRead(path, bytes);
                return bytes;
            } catch (Exception failure) {
                CarpetWorldFiles.unverified("native Scarpet source reading failed");
                throw failure;
            }
        }
    }

    @Pseudo
    @Mixin(targets = "carpet.script.CarpetScriptServer", remap = false)
    static abstract class Uninstall {
        @WrapOperation(method = "uninstallApp", at = @At(value = "INVOKE",
                target = "Ljava/nio/file/Files;move(Ljava/nio/file/Path;Ljava/nio/file/Path;[Ljava/nio/file/CopyOption;)Ljava/nio/file/Path;"))
        private Path roe$observeUninstallMove(Path source, Path target, CopyOption[] options, Operation<Path> original)
                throws IOException {
            try (var mutation = CarpetWorldFiles.beginMutation("Scarpet uninstall rename")) {
                Path result = original.call(source, target, options);
                mutation.success(source, result);
                return result;
            }
        }

        @WrapMethod(method = "uninstallApp")
        private boolean roe$observeNativeUninstallFailure(CommandSourceStack source, String name,
                                                           Operation<Boolean> original) {
            try {
                return original.call(source, name);
            } catch (RuntimeException failure) {
                CarpetWorldFiles.unverified("native Scarpet uninstall failed");
                throw failure;
            }
        }
    }
}
