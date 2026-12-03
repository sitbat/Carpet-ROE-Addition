package dev.roe.carpet.addition.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.serialization.DataResult;
import dev.roe.carpet.addition.checkpoint.storage.CheckpointEntityPoi;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.function.Supplier;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.storage.EntityStorage;
import net.minecraft.world.level.chunk.storage.IOWorker;
import net.minecraft.world.level.chunk.storage.RegionStorageInfo;
import net.minecraft.world.level.chunk.storage.SectionStorage;
import net.minecraft.world.level.chunk.storage.SimpleRegionStorage;
import net.minecraft.world.level.entity.ChunkEntities;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(SimpleRegionStorage.class)
abstract class CheckpointEntityPoiWriteMixin {
    @Unique
    private static final ThreadLocal<Object> roe$compoundWrite = new ThreadLocal<>();

    @Shadow public abstract RegionStorageInfo storageInfo();

    @WrapMethod(method = "write(Lnet/minecraft/world/level/ChunkPos;Lnet/minecraft/nbt/CompoundTag;)Ljava/util/concurrent/CompletableFuture;")
    private CompletableFuture<Void> roe$captureNativePayload(ChunkPos pos, CompoundTag tag,
                                                             Operation<CompletableFuture<Void>> original) {
        var storage = storageInfo();
        if (!CheckpointEntityPoi.tracked(storage)) {
            return original.call(pos, tag);
        }
        CheckpointEntityPoi.nativeWrite(storage, pos, tag);
        Object previous = roe$compoundWrite.get();
        roe$compoundWrite.set(this);
        try {
            return original.call(pos, tag);
        } catch (RuntimeException error) {
            CheckpointEntityPoi.nativeFailure(storage, pos, "Native entity or POI submission failed");
            throw error;
        } finally {
            if (previous == null) {
                roe$compoundWrite.remove();
            } else {
                roe$compoundWrite.set(previous);
            }
        }
    }

    @Inject(method = "write(Lnet/minecraft/world/level/ChunkPos;Ljava/util/function/Supplier;)Ljava/util/concurrent/CompletableFuture;",
            at = @At("HEAD"))
    private void roe$captureNativeDeletion(ChunkPos pos, Supplier<CompoundTag> supplier,
                                           CallbackInfoReturnable<CompletableFuture<Void>> ci) {
        if (supplier == IOWorker.STORE_EMPTY) {
            CheckpointEntityPoi.nativeWrite(storageInfo(), pos, null);
        } else if (CheckpointEntityPoi.tracked(storageInfo()) && roe$compoundWrite.get() != this) {
            CheckpointEntityPoi.nativeFailure(storageInfo(), pos, "Unrecognized native entity or POI write supplier");
        }
    }

    @Mixin(MinecraftServer.class)
    abstract static class Life {
        @Inject(method = "loadLevel", at = @At("HEAD"))
        private void roe$beginBeforeWorldLoad(CallbackInfo ci) {
            CheckpointEntityPoi.start((MinecraftServer) (Object) this);
        }

        @Inject(method = "stopServer", at = @At("HEAD"))
        private void roe$endBeforeServerStop(CallbackInfo ci) {
            CheckpointEntityPoi.stop((MinecraftServer) (Object) this);
        }

        @Inject(method = {"reportChunkSaveFailure", "reportChunkLoadFailure"}, at = @At("HEAD"))
        private void roe$failOnNativeError(Throwable cause, RegionStorageInfo storage, ChunkPos pos, CallbackInfo ci) {
            CheckpointEntityPoi.nativeFailure(storage, pos, "Native entity or POI I/O failed");
        }
    }

    @Mixin(EntityStorage.class)
    abstract static class EntityEncoding {
        @Shadow @Final private SimpleRegionStorage simpleRegionStorage;

        @WrapOperation(method = "storeEntities", at = @At(value = "INVOKE",
                target = "Lnet/minecraft/util/ProblemReporter$ScopedCollector;close()V"), require = 2)
        private void roe$guardPartialEntities(ProblemReporter.ScopedCollector collector, Operation<Void> original,
                                             ChunkEntities<?> entities) {
            if (!collector.isEmpty()) {
                CheckpointEntityPoi.nativeFailure(simpleRegionStorage.storageInfo(), entities.getPos(),
                        "Native entity encoding reported partial data");
            }
            original.call(collector);
        }
    }

    @Mixin(SectionStorage.class)
    abstract static class PoiEncoding {
        @Shadow @Final private SimpleRegionStorage simpleRegionStorage;

        @WrapOperation(method = "writeChunk(Lnet/minecraft/world/level/ChunkPos;Lcom/mojang/serialization/DynamicOps;)Lcom/mojang/serialization/Dynamic;",
                at = @At(value = "INVOKE",
                        target = "Lcom/mojang/serialization/DataResult;resultOrPartial(Ljava/util/function/Consumer;)Ljava/util/Optional;"))
        private Optional<?> roe$guardPartialPoi(DataResult<?> result, Consumer<String> report,
                                                Operation<Optional<?>> original, ChunkPos pos) {
            if (result.error().isPresent()) {
                CheckpointEntityPoi.nativeFailure(simpleRegionStorage.storageInfo(), pos,
                        "Native POI encoding reported partial data");
            }
            return original.call(result, report);
        }
    }
}
