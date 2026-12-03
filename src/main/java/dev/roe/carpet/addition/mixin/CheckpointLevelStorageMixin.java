package dev.roe.carpet.addition.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.roe.carpet.addition.checkpoint.CheckpointRestart;
import dev.roe.carpet.addition.checkpoint.storage.FixedC2meBaseline;
import java.io.IOException;
import java.nio.file.Path;
import net.minecraft.util.DirectoryLock;
import net.minecraft.util.Util;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.level.storage.LevelStorageSource;
import org.slf4j.Logger;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(LevelStorageSource.LevelStorageAccess.class)
abstract class CheckpointLevelStorageMixin implements FixedC2meBaseline.StorageLock {
    @Shadow private DirectoryLock lock;

    @Override
    public boolean roe$ownsSessionLock() {
        return lock != null && lock.isValid();
    }

    @WrapOperation(method = "getUnfixedDataTagWithFallback", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/storage/LevelStorageSource$LevelStorageAccess;restoreLevelDataFromOld()Z"))
    private boolean roe$protectPrimaryWorldData(LevelStorageSource.LevelStorageAccess storage,
                                                 Operation<Boolean> original) {
        // Keep the original on disk so a fallback cannot masquerade as the paired primary save.
        return !CheckpointRestart.hasCheckpointMarker(storage.getLevelPath(LevelResource.ROOT))
                && original.call(storage);
    }

    @WrapOperation(method = "saveLevelData(Lnet/minecraft/nbt/CompoundTag;)V", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/util/Util;safeReplaceFile(Ljava/nio/file/Path;Ljava/nio/file/Path;Ljava/nio/file/Path;)V"))
    private void roe$observeLevelDataReplace(Path target, Path temporary, Path old, Operation<Void> original) {
        if (!CheckpointRestart.isSavingCheckpointData(target)) {
            original.call(target, temporary, old);
        } else if (!Util.safeReplaceOrMoveFile(target, temporary, old, false)) {
            CheckpointRestart.reportSavedDataFailure(target, new IOException("Could not replace the primary world save"));
        }
    }

    @WrapOperation(method = "saveLevelData(Lnet/minecraft/nbt/CompoundTag;)V", at = @At(value = "INVOKE",
            target = "Lorg/slf4j/Logger;error(Ljava/lang/String;Ljava/lang/Object;Ljava/lang/Object;)V"))
    private void roe$observeLevelDataWriteFailure(Logger logger, String message, Object directory, Object failure,
                                                  Operation<Void> original) {
        CheckpointRestart.reportSavedDataFailure(((Path) directory).resolve("level.dat"), (Throwable) failure);
        original.call(logger, message, directory, failure);
    }
}
