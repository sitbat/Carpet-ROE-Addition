package dev.roe.carpet.addition.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import dev.roe.carpet.addition.checkpoint.CheckpointRestart;
import java.io.IOException;
import java.nio.file.Path;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.storage.RegionFileStorage;
import net.minecraft.world.level.chunk.storage.RegionStorageInfo;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

@Mixin(RegionFileStorage.class)
abstract class CheckpointRegionSaveMixin {
    @Shadow @Final private Path folder;
    @Shadow @Final private RegionStorageInfo info;

    @WrapMethod(method = "write")
    private void roe$observeRegionWrite(ChunkPos pos, CompoundTag data, Operation<Void> original) throws IOException {
        try {
            original.call(pos, data);
        } catch (Exception exception) {
            // Capture the I/O failure before IOWorker completes or removes the pending write.
            CheckpointRestart.reportRegionSaveFailure(folder, info, pos, exception);
            throw exception;
        }
    }
}
