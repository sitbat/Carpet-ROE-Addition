package dev.roe.carpet.addition.mixin;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.stream.JsonWriter;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import dev.roe.carpet.addition.checkpoint.CheckpointRestart;
import dev.roe.carpet.addition.checkpoint.storage.FixedCheckpointAux;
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
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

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
    private void roe$trackPlayerReplace(Path target, Path temporary, Path old, Operation<Void> original,
                                        @Local CompoundTag result, @Local ProblemReporter.ScopedCollector problems) {
        boolean track = FixedCheckpointAux.observes(target);
        if (!CheckpointRestart.isSavingCheckpointData(target) && !track) {
            original.call(target, temporary, old);
        } else if (!Util.safeReplaceOrMoveFile(target, temporary, old, false)) {
            FixedCheckpointAux.failed(target, "native player data replacement failed");
            CheckpointRestart.reportSavedDataFailure(target, new IOException("Could not replace the player save"));
        } else if (track) {
            if (problems.isEmpty()) {
                FixedCheckpointAux.nativePlayerNbt(target, result);
            } else {
                FixedCheckpointAux.failed(target, "native player output reported incomplete state");
            }
        }
    }

    @WrapOperation(method = "save", at = @At(value = "INVOKE",
            target = "Lorg/slf4j/Logger;warn(Ljava/lang/String;Ljava/lang/Object;)V"))
    private void roe$trackPlayerWriteFailure(Logger logger, String message, Object player, Operation<Void> original,
                                              @Local Exception exception) {
        FixedCheckpointAux.failed(playerDir.toPath(), "native player data write failed");
        CheckpointRestart.reportSavedDataFailure(playerDir.toPath(), exception);
        original.call(logger, message, player);
    }

    @WrapOperation(method = "load(Lnet/minecraft/server/players/NameAndId;Ljava/lang/String;)Ljava/util/Optional;",
            at = @At(value = "INVOKE", target = "Lorg/slf4j/Logger;warn(Ljava/lang/String;Ljava/lang/Object;)V"))
    private void roe$trackPlayerReadFailure(Logger logger, String message, Object player, Operation<Void> original) {
        FixedCheckpointAux.failed(playerDir.toPath(), "native player data read failed");
        original.call(logger, message, player);
    }

    @Mixin(ServerStatsCounter.class)
    public static abstract class Stats implements FixedCheckpointAux.StatsAccess {
        @Shadow @Final private Path file;
        @Shadow protected abstract JsonElement toJson();

        @Override
        public Path roe$fixedStatsPath() {
            return file;
        }

        @Override
        public JsonElement roe$fixedStatsJson() {
            return toJson();
        }

        @WrapOperation(method = "save", at = @At(value = "INVOKE", target =
                "Lcom/google/gson/Gson;toJson(Lcom/google/gson/JsonElement;Lcom/google/gson/stream/JsonWriter;)V"))
        private void roe$recordStatsBeforeEviction(Gson gson, JsonElement value, JsonWriter writer,
                                                   Operation<Void> original) {
            original.call(gson, value, writer);
            FixedCheckpointAux.nativePlayerJson(file, value);
        }

        @WrapOperation(method = "save", at = @At(value = "INVOKE",
                target = "Lorg/slf4j/Logger;error(Ljava/lang/String;Ljava/lang/Object;Ljava/lang/Object;)V"))
        private void roe$trackStatsWriteFailure(Logger logger, String message, Object path, Object failure,
                                                Operation<Void> original) {
            FixedCheckpointAux.failed((Path) path, "native player statistics write failed");
            CheckpointRestart.reportSavedDataFailure((Path) path, (Throwable) failure);
            original.call(logger, message, path, failure);
        }

        @WrapOperation(method = "<init>", at = @At(value = "INVOKE",
                target = "Lorg/slf4j/Logger;error(Ljava/lang/String;Ljava/lang/Object;Ljava/lang/Object;)V"))
        private void roe$trackStatsReadFailure(Logger logger, String message, Object path, Object failure,
                                               Operation<Void> original) {
            FixedCheckpointAux.failed((Path) path, "native player statistics read failed");
            original.call(logger, message, path, failure);
        }

        @Inject(method = "lambda$parse$0", at = @At("HEAD"))
        private void roe$trackPartialStats(String message, CallbackInfo ci) {
            FixedCheckpointAux.failed(file, "native player statistics read was incomplete");
        }
    }

    @Mixin(PlayerAdvancements.class)
    public static abstract class Advancements implements FixedCheckpointAux.AdvancementsAccess {
        @Shadow @Final private Path playerSavePath;
        @Shadow public abstract void save();
        @Unique private boolean roe$encodingAuxiliaryCut;
        @Unique private JsonElement roe$encodedAuxiliaryCut;

        @Override
        public Path roe$fixedAdvancementsPath() {
            return playerSavePath;
        }

        @Override
        public JsonElement roe$fixedAdvancementsJson() {
            roe$encodingAuxiliaryCut = true;
            try {
                save();
                if (roe$encodedAuxiliaryCut == null) {
                    throw new IllegalStateException("native advancement encoding did not reach its capture boundary");
                }
                return roe$encodedAuxiliaryCut;
            } finally {
                roe$encodingAuxiliaryCut = false;
                roe$encodedAuxiliaryCut = null;
            }
        }

        @Inject(method = "save", at = @At(value = "INVOKE",
                target = "Lnet/minecraft/util/FileUtil;createDirectoriesSafe(Ljava/nio/file/Path;)V"), cancellable = true)
        private void roe$captureAdvancementOutputBeforeIo(CallbackInfo ci, @Local JsonElement value) {
            if (roe$encodingAuxiliaryCut) {
                roe$encodedAuxiliaryCut = value;
                ci.cancel();
            }
        }

        @WrapOperation(method = "save", at = @At(value = "INVOKE", target =
                "Lcom/google/gson/Gson;toJson(Lcom/google/gson/JsonElement;Lcom/google/gson/stream/JsonWriter;)V"))
        private void roe$recordAdvancementsBeforeEviction(Gson gson, JsonElement value, JsonWriter writer,
                                                          Operation<Void> original) {
            original.call(gson, value, writer);
            FixedCheckpointAux.nativePlayerJson(playerSavePath, value);
        }

        @WrapOperation(method = "save", at = @At(value = "INVOKE",
                target = "Lorg/slf4j/Logger;error(Ljava/lang/String;Ljava/lang/Object;Ljava/lang/Object;)V"))
        private void roe$trackAdvancementWriteFailure(Logger logger, String message, Object path, Object failure,
                                                      Operation<Void> original) {
            FixedCheckpointAux.failed((Path) path, "native player advancements write failed");
            CheckpointRestart.reportSavedDataFailure((Path) path, (Throwable) failure);
            original.call(logger, message, path, failure);
        }

        @WrapOperation(method = "load", at = @At(value = "INVOKE",
                target = "Lorg/slf4j/Logger;error(Ljava/lang/String;Ljava/lang/Object;Ljava/lang/Object;)V"))
        private void roe$trackAdvancementReadFailure(Logger logger, String message, Object path, Object failure,
                                                     Operation<Void> original) {
            FixedCheckpointAux.failed((Path) path, "native player advancements read failed");
            original.call(logger, message, path, failure);
        }
    }
}
