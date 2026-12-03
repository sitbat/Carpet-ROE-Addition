package dev.roe.carpet.addition.mixin.fixedc2me;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import dev.roe.carpet.addition.checkpoint.storage.CheckpointEntityPoi;
import dev.roe.carpet.addition.checkpoint.storage.FixedC2meTerrain;
import java.nio.ByteBuffer;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;
import java.util.function.BiFunction;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.storage.RegionFile;
import net.minecraft.world.level.chunk.storage.RegionFileStorage;
import org.slf4j.Logger;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Pseudo
@Mixin(targets = "com.ishland.c2me.rewrites.chunkio.common.C2MEStorageThread", remap = false)
abstract class FixedC2mePhysicalIoMixin {
    @Shadow @Final private RegionFileStorage storage;

    @Inject(method = "lambda$writeChunk$0", at = @At("HEAD"))
    private void roe$bindNativePayload(long pos, CompletionStage<?> token, @Coerce Object data, CallbackInfo callback) {
        try {
            FixedC2meTerrain.bindNativeWrite(storage.info(), ChunkPos.unpack(pos), token, data);
        } catch (RuntimeException | LinkageError error) {
            roe$recordFailure(pos, error);
        }
    }

    @Inject(method = "lambda$writeChunk$2", at = @At(value = "INVOKE", shift = At.Shift.AFTER,
            target = "Lcom/ishland/c2me/base/mixin/access/IRegionFile;invokeWriteChunk(Lnet/minecraft/world/level/ChunkPos;Ljava/nio/ByteBuffer;)V"))
    private void roe$confirmedPhysicalWrite(long pos, CompletionStage<?> token, @Coerce Object compressed,
            CallbackInfo callback, @Local RegionFile file, @Local ByteBuffer bytes) {
        roe$confirmedPhysicalChange(pos, token, file, bytes);
    }

    @Inject(method = "lambda$writeChunk$0", at = @At(value = "INVOKE", shift = At.Shift.AFTER,
            target = "Lnet/minecraft/world/level/chunk/storage/RegionFile;clear(Lnet/minecraft/world/level/ChunkPos;)V"))
    private void roe$confirmedPhysicalDelete(long pos, CompletionStage<?> token, @Coerce Object data,
            CallbackInfo callback, @Local RegionFile file) {
        roe$confirmedPhysicalChange(pos, token, file, null);
    }

    @org.spongepowered.asm.mixin.Unique
    private void roe$confirmedPhysicalChange(long packedPos, CompletionStage<?> token, RegionFile file, ByteBuffer bytes) {
        try {
            FixedC2meTerrain.nativePhysicalWrite(storage.info(), ChunkPos.unpack(packedPos), token, file.getPath(), bytes);
        } catch (RuntimeException | LinkageError error) {
            roe$recordFailure(packedPos, error);
        }
    }

    @WrapOperation(method = "lambda$writeChunk$0", at = @At(value = "INVOKE",
            target = "Lorg/slf4j/Logger;error(Ljava/lang/String;Ljava/lang/Throwable;)V"))
    private void roe$onSynchronousPhysicalError(Logger logger, String message, Throwable cause,
            Operation<Void> original, long pos, CompletionStage<?> stage, @Coerce Object data) {
        roe$recordFailure(pos, cause);
        original.call(logger, message, cause);
    }

    @WrapOperation(method = "lambda$writeChunk$0", at = @At(value = "INVOKE",
            target = "Ljava/util/concurrent/CompletableFuture;handleAsync(Ljava/util/function/BiFunction;"
                    + "Ljava/util/concurrent/Executor;)Ljava/util/concurrent/CompletableFuture;"))
    private CompletableFuture<Void> roe$onAsynchronousPhysicalError(CompletableFuture<Void> result,
            BiFunction<Void, Throwable, Void> handler, Executor worker, Operation<CompletableFuture<Void>> original,
            @Local(argsOnly = true) long pos) {
        BiFunction<Void, Throwable, Void> watched = (value, cause) -> {
            if (cause != null) {
                roe$recordFailure(pos, cause);
            }
            return handler.apply(value, cause);
        };
        return original.call(result, watched, worker);
    }

    @org.spongepowered.asm.mixin.Unique
    private void roe$recordFailure(long packedPos, Throwable cause) {
        var pos = ChunkPos.unpack(packedPos);
        var info = storage.info();
        CheckpointEntityPoi.nativeFailure(info, pos, cause.toString());
        FixedC2meTerrain.nativeFailure(null, info, pos, cause);
    }
}
