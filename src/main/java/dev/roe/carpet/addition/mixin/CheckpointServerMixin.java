package dev.roe.carpet.addition.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.roe.carpet.addition.checkpoint.CheckpointRestart;
import java.util.function.BooleanSupplier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.storage.RegionStorageInfo;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(MinecraftServer.class)
abstract class CheckpointServerMixin {
    @Inject(method = "loadLevel", at = @At("HEAD"))
    private void roe$readRestartCheckpoint(CallbackInfo ci) {
        CheckpointRestart.beforeWorldLoad((MinecraftServer) (Object) this);
    }

    @Inject(method = "loadLevel", at = @At("RETURN"))
    private void roe$prepareRestartCheckpoint(CallbackInfo ci) {
        CheckpointRestart.afterWorldLoad((MinecraftServer) (Object) this);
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
        CheckpointRestart.reportChunkSaveFailure((MinecraftServer) (Object) this, storage, pos, cause);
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
