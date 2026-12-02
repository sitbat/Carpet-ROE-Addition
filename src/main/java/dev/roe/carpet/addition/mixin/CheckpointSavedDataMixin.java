package dev.roe.carpet.addition.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import dev.roe.carpet.addition.checkpoint.CheckpointRestart;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.level.saveddata.SavedData;
import net.minecraft.world.level.saveddata.SavedDataType;
import net.minecraft.world.level.storage.SavedDataStorage;
import org.slf4j.Logger;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(SavedDataStorage.class)
abstract class CheckpointSavedDataMixin {
    @Shadow @Final private Path dataFolder;
    @Shadow @Final private Map<SavedDataType<?>, Optional<SavedData>> cache;
    @Shadow private CompletableFuture<?> pendingWriteFuture;

    @Unique private final Set<SavedDataType<?>> roe$failedWrites = ConcurrentHashMap.newKeySet();

    @Inject(method = "saveAndJoin", at = @At("HEAD"))
    private void roe$awaitPriorWritesBeforeCheckpoint(CallbackInfo ci) {
        if (CheckpointRestart.isSavingCheckpointData(dataFolder)) {
            // Vanilla can return an already-completed future when the current dirty set is empty.
            pendingWriteFuture.join();
        }
    }

    @Inject(method = "collectDirtyTagsToSave", at = @At("HEAD"))
    private void roe$restoreDirtyFlags(CallbackInfoReturnable<Map<SavedDataType<?>, CompoundTag>> cir) {
        for (SavedDataType<?> type : roe$failedWrites) {
            // Read and change the storage cache on its owning thread, never on an I/O worker.
            cache.getOrDefault(type, Optional.empty()).ifPresent(SavedData::setDirty);
        }
    }

    @Inject(method = "tryWrite", at = @At("HEAD"))
    private void roe$beginWrite(SavedDataType<?> type, CompoundTag tag, CallbackInfo ci) {
        roe$failedWrites.remove(type);
    }

    @WrapOperation(method = "tryWrite", at = @At(value = "INVOKE",
            target = "Lorg/slf4j/Logger;error(Ljava/lang/String;Ljava/lang/Object;Ljava/lang/Object;)V"))
    private void roe$trackFailedWrite(Logger logger, String message, Object fileName, Object failure,
                                      Operation<Void> original, @Local(argsOnly = true) SavedDataType<?> type,
                                      @Local Path path) {
        roe$failedWrites.add(type);
        CheckpointRestart.reportSavedDataFailure(path, (Throwable) failure);
        original.call(logger, message, fileName, failure);
    }
}
