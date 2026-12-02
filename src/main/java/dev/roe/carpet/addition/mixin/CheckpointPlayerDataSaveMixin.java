package dev.roe.carpet.addition.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import dev.roe.carpet.addition.checkpoint.CheckpointRestart;
import java.io.File;
import java.io.IOException;
import java.nio.file.Path;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.PlayerAdvancements;
import net.minecraft.stats.ServerStatsCounter;
import net.minecraft.util.ProblemReporter;
import net.minecraft.util.Util;
import net.minecraft.world.level.storage.PlayerDataStorage;
import net.minecraft.world.level.storage.TagValueOutput;
import org.slf4j.Logger;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(PlayerDataStorage.class)
abstract class CheckpointPlayerDataSaveMixin {
    @Shadow @Final private File playerDir;

    @WrapOperation(method = "save", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/storage/TagValueOutput;buildResult()Lnet/minecraft/nbt/CompoundTag;"))
    private CompoundTag roe$trackPlayerEncoding(TagValueOutput output, Operation<CompoundTag> original,
                                                 @Local ProblemReporter.ScopedCollector problems) {
        CompoundTag result = original.call(output);
        Path path = playerDir.toPath();
        if (CheckpointRestart.isSavingCheckpointData(path) && !problems.isEmpty()) {
            CheckpointRestart.reportSavedDataFailure(path, new IOException(problems.getTreeReport()));
        }
        return result;
    }

    @WrapOperation(method = "save", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/util/Util;safeReplaceFile(Ljava/nio/file/Path;Ljava/nio/file/Path;Ljava/nio/file/Path;)V"))
    private void roe$trackPlayerReplace(Path target, Path temporary, Path old, Operation<Void> original) {
        if (!CheckpointRestart.isSavingCheckpointData(target)) {
            original.call(target, temporary, old);
        } else if (!Util.safeReplaceOrMoveFile(target, temporary, old, false)) {
            CheckpointRestart.reportSavedDataFailure(target, new IOException("Could not replace the player save"));
        }
    }

    @WrapOperation(method = "save", at = @At(value = "INVOKE",
            target = "Lorg/slf4j/Logger;warn(Ljava/lang/String;Ljava/lang/Object;)V"))
    private void roe$trackPlayerWriteFailure(Logger logger, String message, Object player, Operation<Void> original,
                                              @Local Exception exception) {
        CheckpointRestart.reportSavedDataFailure(playerDir.toPath(), exception);
        original.call(logger, message, player);
    }

    @Mixin(ServerStatsCounter.class)
    public static abstract class Stats {
        @WrapOperation(method = "save", at = @At(value = "INVOKE",
                target = "Lorg/slf4j/Logger;error(Ljava/lang/String;Ljava/lang/Object;Ljava/lang/Object;)V"))
        private void roe$trackStatsWriteFailure(Logger logger, String message, Object path, Object failure,
                                                Operation<Void> original) {
            CheckpointRestart.reportSavedDataFailure((Path) path, (Throwable) failure);
            original.call(logger, message, path, failure);
        }
    }

    @Mixin(PlayerAdvancements.class)
    public static abstract class Advancements {
        @WrapOperation(method = "save", at = @At(value = "INVOKE",
                target = "Lorg/slf4j/Logger;error(Ljava/lang/String;Ljava/lang/Object;Ljava/lang/Object;)V"))
        private void roe$trackAdvancementWriteFailure(Logger logger, String message, Object path, Object failure,
                                                      Operation<Void> original) {
            CheckpointRestart.reportSavedDataFailure((Path) path, (Throwable) failure);
            original.call(logger, message, path, failure);
        }
    }
}
