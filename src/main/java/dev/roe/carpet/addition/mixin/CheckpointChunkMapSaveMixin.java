package dev.roe.carpet.addition.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import dev.roe.carpet.addition.checkpoint.CheckpointRestart;
import dev.roe.carpet.addition.checkpoint.storage.FixedC2meTerrain;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.Supplier;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.storage.RegionStorageInfo;
import net.minecraft.world.level.chunk.storage.SerializableChunkData;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(ChunkMap.class)
abstract class CheckpointChunkMapSaveMixin {
    @Shadow @Final private ServerLevel level;

    @WrapOperation(method = "save", at = @At(value = "INVOKE",
            target = "Ljava/util/concurrent/CompletableFuture;supplyAsync(Ljava/util/function/Supplier;Ljava/util/concurrent/Executor;)Ljava/util/concurrent/CompletableFuture;"))
    private CompletableFuture<CompoundTag> roe$versionNativeSnapshot(Supplier<CompoundTag> original, Executor worker,
            Operation<CompletableFuture<CompoundTag>> operation, @Local SerializableChunkData snapshot) {
        return operation.call(FixedC2meTerrain.nativeSnapshot(level, snapshot, original), worker);
    }

    @WrapOperation(method = "save", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/level/ChunkMap;write(Lnet/minecraft/world/level/ChunkPos;Ljava/util/function/Supplier;)Ljava/util/concurrent/CompletableFuture;"))
    private CompletableFuture<Void> roe$watchChunkWrite(ChunkMap map, ChunkPos pos, Supplier<CompoundTag> tag,
                                                         Operation<CompletableFuture<Void>> original,
                                                         @Local(argsOnly = true) ChunkAccess chunk) {
        CompletableFuture<Void> write = original.call(map, pos, tag);
        CheckpointRestart.watchCheckpointChunkWrite(level.getServer(), map.storageInfo(), chunk, write);
        return write;
    }

    @WrapOperation(method = "save", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/MinecraftServer;reportChunkSaveFailure(Ljava/lang/Throwable;Lnet/minecraft/world/level/chunk/storage/RegionStorageInfo;Lnet/minecraft/world/level/ChunkPos;)V"))
    private void roe$retryFailedChunkCapture(MinecraftServer server, Throwable cause, RegionStorageInfo storage,
                                            ChunkPos pos, Operation<Void> original,
                                            @Local(argsOnly = true) ChunkAccess chunk) {
        CheckpointRestart.markCheckpointChunkForRetry(server, chunk);
        original.call(server, cause, storage, pos);
    }
}
