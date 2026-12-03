package dev.roe.carpet.addition.mixin.fixedreplayscope;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.roe.carpet.addition.checkpoint.storage.FixedReplayWorldScope;
import java.nio.file.FileVisitResult;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.List;
import net.minecraft.server.level.ServerPlayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Pseudo
@Mixin(targets = "me.senseiwells.replay.ServerReplay", remap = false)
public abstract class ReplayScopeMixin {
    @WrapMethod(method = {"onInitialize", "reload"})
    private void roe$observeConfig(Operation<Void> original) {
        FixedReplayWorldScope.beginConfiguration();
        try {
            original.call();
        } finally {
            FixedReplayWorldScope.endConfiguration();
        }
    }

    @WrapMethod(method = "updateConfig")
    private void roe$observeConfigUpdate(@Coerce Object update, Operation<Void> original) {
        FixedReplayWorldScope.beginConfiguration();
        try {
            original.call(update);
        } finally {
            FixedReplayWorldScope.endConfiguration();
        }
    }

    @Pseudo
    @Mixin(targets = "net.casual.arcade.replay.io.ReplayFormat", remap = false)
    public abstract static class Factory {
        @Inject(method = "writer", at = @At("HEAD"))
        private void roe$observeWriterRoot(Path root, CallbackInfoReturnable<Object> cir) {
            FixedReplayWorldScope.directory(root, "Replay writer root");
        }
    }

    @Pseudo
    @Mixin(targets = {"net.casual.arcade.replay.io.writer.flashback.FlashbackWriter",
            "net.casual.arcade.replay.io.writer.replay_mod.ReplayModWriter"}, remap = false)
    public abstract static class Writer {
        @ModifyVariable(method = "<init>", at = @At("HEAD"), argsOnly = true, ordinal = 0)
        private static Path roe$observeResolvedOutput(Path path) {
            FixedReplayWorldScope.recording(path, "Replay resolved writer");
            return path;
        }
    }

    @Pseudo
    @Mixin(targets = "me.senseiwells.replay.processor.RecorderRecoverer", remap = false)
    public abstract static class Recovery {
        @Inject(method = "tryRecoverReplay", at = @At("HEAD"))
        private void roe$observeActualRecovery(Path path, CallbackInfo ci) {
            FixedReplayWorldScope.recording(path, "Replay asynchronous recovery");
        }
    }

    @Pseudo
    @Mixin(targets = "me.senseiwells.replay.config.ReplayConfig", remap = false)
    public abstract static class Roots {
        @Inject(method = "getRootRecordingPaths", at = @At("RETURN"))
        private void roe$observeSelectedCleanerRoots(CallbackInfoReturnable<List<Path>> cir) {
            for (Path root : cir.getReturnValue()) {
                FixedReplayWorldScope.directory(root, "Replay cleaner root");
            }
        }
    }

    @Pseudo
    @Mixin(targets = "me.senseiwells.replay.processor.ReplayCleanerUpper", remap = false)
    public abstract static class Cleaner {
        @Inject(method = "cleanUpFiles_LRDsOJo$lambda$0$0", at = @At("HEAD"))
        private static void roe$observeActualCleaner(long age, Path path, BasicFileAttributes info,
                                                     CallbackInfoReturnable<FileVisitResult> cir) {
            FixedReplayWorldScope.file(path, "Replay cleaner file");
        }
    }

    @Pseudo
    @Mixin(targets = "net.casual.arcade.replay.viewer.ReplayViewers", remap = false)
    public abstract static class Viewer {
        @Inject(method = "create", at = @At("HEAD"))
        private static void roe$observeViewerCache(Path path, ServerPlayer player, CallbackInfoReturnable<Object> cir) {
            FixedReplayWorldScope.recording(path, "Replay viewer and cache");
        }
    }

    @Pseudo
    @Mixin(targets = "net.casual.arcade.replay.io.ReplayModIO", remap = false)
    public abstract static class Cache {
        @Inject(method = "deleteCaches", at = @At("HEAD"))
        private void roe$observeActualCacheDelete(Path path, CallbackInfo ci) {
            FixedReplayWorldScope.recording(path, "Replay archive cache deletion");
        }
    }

    @Pseudo
    @Mixin(targets = "net.casual.arcade.replay.util.io.ResourcePackCache", remap = false)
    public abstract static class ResourceCache {
        @WrapOperation(method = "download$lambda$0", at = @At(value = "INVOKE",
                target = "Ljava/nio/file/Files;write(Ljava/nio/file/Path;[B[Ljava/nio/file/OpenOption;)Ljava/nio/file/Path;"))
        private static Path roe$observePackWrite(Path target, byte[] data, OpenOption[] options, Operation<Path> original) {
            FixedReplayWorldScope.file(target, "Arcade download cache file");
            return original.call(target, data, options);
        }
    }
}
