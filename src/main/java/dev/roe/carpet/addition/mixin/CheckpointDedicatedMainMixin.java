package dev.roe.carpet.addition.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.roe.carpet.addition.checkpoint.CheckpointRestart;
import net.minecraft.server.Main;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.level.storage.LevelStorageSource;
import net.minecraft.world.level.storage.WorldData;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(Main.class)
abstract class CheckpointDedicatedMainMixin {
    @WrapOperation(method = "main", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/storage/LevelStorageSource$LevelStorageAccess;saveDataTag(Lnet/minecraft/world/level/storage/WorldData;)V"))
    private static void roe$protectInitialWorldSave(LevelStorageSource.LevelStorageAccess storage, WorldData data,
                                                    Operation<Void> original) {
        // This vanilla save runs before MinecraftServer exists and would overwrite the batch.
        if (!CheckpointRestart.hasCheckpointMarker(storage.getLevelPath(LevelResource.ROOT))) {
            original.call(storage, data);
        }
    }
}
