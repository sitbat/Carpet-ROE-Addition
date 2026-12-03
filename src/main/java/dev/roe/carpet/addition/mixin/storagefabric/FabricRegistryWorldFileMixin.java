package dev.roe.carpet.addition.mixin.storagefabric;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.roe.carpet.addition.checkpoint.storage.FabricRegistryWorldFile;
import java.nio.file.Path;
import net.minecraft.core.RegistryAccess;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.level.storage.LevelStorageSource;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Pseudo
@Mixin(targets = "net.fabricmc.fabric.impl.registry.sync.validate.RegistryCustomContentState", remap = false)
abstract class FabricRegistryWorldFileMixin {
    @Inject(method = "writeIfNeeded", at = @At("HEAD"))
    private static void roe$begin(LevelStorageSource.LevelStorageAccess storage, RegistryAccess registries, CallbackInfo ci) {
        FabricRegistryWorldFile.begin(storage.getLevelPath(LevelResource.ROOT));
    }

    @WrapOperation(method = "writeFile", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/nbt/NbtIo;writeCompressed(Lnet/minecraft/nbt/CompoundTag;Ljava/nio/file/Path;)V"))
    private static void roe$recordWrittenContents(CompoundTag contents, Path file, Operation<Void> original) {
        original.call(contents, file);
        FabricRegistryWorldFile.observeNativeContents(file, contents);
    }

    @Inject(method = "writeIfNeeded", at = @At(value = "INVOKE",
            target = "Lorg/slf4j/Logger;error(Ljava/lang/String;Ljava/lang/Throwable;)V"))
    private static void roe$fail(LevelStorageSource.LevelStorageAccess storage, RegistryAccess registries, CallbackInfo ci) {
        FabricRegistryWorldFile.fail(storage.getLevelPath(LevelResource.ROOT));
    }

    @Inject(method = "writeIfNeeded", at = @At(value = "RETURN", ordinal = 0))
    private static void roe$absent(LevelStorageSource.LevelStorageAccess storage, RegistryAccess registries, CallbackInfo ci) {
        FabricRegistryWorldFile.complete(storage.getLevelPath(LevelResource.ROOT), true);
    }

    @Inject(method = "writeIfNeeded", at = @At(value = "RETURN", ordinal = 1))
    private static void roe$published(LevelStorageSource.LevelStorageAccess storage, RegistryAccess registries, CallbackInfo ci) {
        FabricRegistryWorldFile.complete(storage.getLevelPath(LevelResource.ROOT), false);
    }
}
