package dev.roe.carpet.addition.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.roe.carpet.addition.checkpoint.CheckpointRestart;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.level.storage.LevelStorageSource;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(LevelStorageSource.LevelStorageAccess.class)
abstract class CheckpointLevelStorageMixin {
    @WrapOperation(method = "getUnfixedDataTagWithFallback", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/storage/LevelStorageSource$LevelStorageAccess;restoreLevelDataFromOld()Z"))
    private boolean roe$protectPrimaryWorldData(LevelStorageSource.LevelStorageAccess storage,
                                                 Operation<Boolean> original) {
        // Keep the original on disk so a fallback cannot masquerade as the paired primary save.
        return !CheckpointRestart.hasCheckpointMarker(storage.getLevelPath(LevelResource.ROOT))
                && original.call(storage);
    }
}
