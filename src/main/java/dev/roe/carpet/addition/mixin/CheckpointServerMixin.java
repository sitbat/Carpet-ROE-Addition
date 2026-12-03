package dev.roe.carpet.addition.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.roe.carpet.addition.checkpoint.CheckpointRestart;
import dev.roe.carpet.addition.checkpoint.storage.FixedC2meBaseline;
import dev.roe.carpet.addition.checkpoint.storage.FixedC2meTerrain;
import dev.roe.carpet.addition.checkpoint.storage.NativeModFiles;
import dev.roe.carpet.addition.checkpoint.storage.xaero.XaeroMapProperties;
import java.util.function.BooleanSupplier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.storage.RegionStorageInfo;
import net.minecraft.world.level.storage.LevelStorageSource;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(MinecraftServer.class)
abstract class CheckpointServerMixin {
    @Shadow @Final protected LevelStorageSource.LevelStorageAccess storageSource;

    @Inject(method = "loadLevel", at = @At("HEAD"))
    private void roe$readRestartCheckpoint(CallbackInfo ci) {
        var server = (MinecraftServer) (Object) this;
        var lock = (FixedC2meBaseline.StorageLock) (Object) storageSource;
        NativeModFiles.attach(server);
        if (FixedC2meBaseline.enabled()) {
            XaeroMapProperties.attach(server);
        }
        FixedC2meBaseline.attach(server, lock::roe$ownsSessionLock);
        FixedC2meTerrain.attach(server);
        CheckpointRestart.beforeWorldLoad(server);
    }

    @Inject(method = "loadLevel", at = @At("RETURN"))
    private void roe$prepareRestartCheckpoint(CallbackInfo ci) {
        var server = (MinecraftServer) (Object) this;
        NativeModFiles.verifyBaseline(server);
        CheckpointRestart.afterWorldLoad(server);
    }

    @Inject(method = "tickServer", at = @At("HEAD"))
    private void roe$pauseBeforeSimulating(BooleanSupplier haveTime, CallbackInfo ci) {
        CheckpointRestart.beforeTick((MinecraftServer) (Object) this);
    }

    @Inject(method = "runServer", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/MinecraftServer;waitUntilNextTick()V", shift = At.Shift.AFTER))
    private void roe$checkpointAtTickBoundary(CallbackInfo ci) {
        CheckpointRestart.afterTick((MinecraftServer) (Object) this);
    }

    @WrapOperation(method = "tickServer", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/MinecraftServer;pauseWhenEmptySeconds()I"))
    private int roe$keepLoadingOnAnEmptyServer(MinecraftServer server, Operation<Integer> original) {
        return CheckpointRestart.isRecovering(server) ? -1 : original.call(server);
    }

    @Inject(method = "reportChunkSaveFailure", at = @At("HEAD"))
    private void roe$observeChunkSaveFailure(Throwable cause, RegionStorageInfo storage, ChunkPos pos, CallbackInfo ci) {
        FixedC2meTerrain.nativeFailure((MinecraftServer) (Object) this, storage, pos, cause);
        CheckpointRestart.reportChunkSaveFailure((MinecraftServer) (Object) this, storage, pos, cause);
    }

    @Inject(method = "reportChunkLoadFailure", at = @At("HEAD"))
    private void roe$observeChunkLoadFailure(Throwable cause, RegionStorageInfo storage, ChunkPos pos, CallbackInfo ci) {
        FixedC2meTerrain.nativeFailure((MinecraftServer) (Object) this, storage, pos, cause);
    }

    @Inject(method = "stopServer", at = @At("RETURN"))
    private void roe$detachFixedStorage(CallbackInfo ci) {
        var server = (MinecraftServer) (Object) this;
        CheckpointRestart.closeNativeBackup(server);
        NativeModFiles.detach(server);
        XaeroMapProperties.detach(server);
        FixedC2meTerrain.detach(server);
        FixedC2meBaseline.detach(server);
    }

    @Inject(method = "saveEverything", at = @At("HEAD"), cancellable = true)
    private void roe$protectCheckpointSave(boolean silent, boolean flush, boolean force, CallbackInfoReturnable<Boolean> cir) {
        if (CheckpointRestart.isWorldSaveProtected((MinecraftServer) (Object) this)) {
            cir.setReturnValue(false);
        }
    }

    @WrapOperation(method = "stopServer", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/MinecraftServer;saveAllChunks(ZZZ)Z"))
    private boolean roe$protectCheckpointSaveAtShutdown(MinecraftServer server, boolean silent, boolean flush,
                                                       boolean force, Operation<Boolean> original) {
        // Recovery needs its untouched save. A successful checkpoint already flushed its batch.
        return !CheckpointRestart.isWorldSaveProtected(server) && original.call(server, silent, flush, force);
    }
}
