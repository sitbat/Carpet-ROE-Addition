package dev.roe.carpet.addition.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.roe.carpet.addition.checkpoint.CheckpointRestart;
import java.util.function.BooleanSupplier;
import net.minecraft.server.MinecraftServer;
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

    @Inject(method = "saveEverything", at = @At("HEAD"), cancellable = true)
    private void roe$protectCheckpointSave(boolean silent, boolean flush, boolean force, CallbackInfoReturnable<Boolean> cir) {
        if (CheckpointRestart.isRecovering((MinecraftServer) (Object) this)) {
            cir.setReturnValue(false);
        }
    }

    @WrapOperation(method = "stopServer", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/MinecraftServer;saveAllChunks(ZZZ)Z"))
    private boolean roe$protectCheckpointOnInterruptedRecovery(MinecraftServer server, boolean silent, boolean flush,
                                                              boolean force, Operation<Boolean> original) {
        return !CheckpointRestart.isRecovering(server) && original.call(server, silent, flush, force);
    }
}
