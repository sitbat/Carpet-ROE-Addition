package dev.roe.carpet.addition.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.serialization.DataResult;
import dev.roe.carpet.addition.checkpoint.storage.FixedCheckpointAux;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.PlayerAdvancements;
import net.minecraft.server.ServerScoreboard;
import net.minecraft.server.players.PlayerList;
import net.minecraft.stats.ServerStatsCounter;
import net.minecraft.world.level.saveddata.SavedData;
import net.minecraft.world.level.saveddata.SavedDataType;
import net.minecraft.world.level.storage.SavedDataStorage;
import net.minecraft.world.scores.ScoreboardSaveData;
import org.slf4j.Logger;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(MinecraftServer.class)
abstract class FixedCheckpointAuxMixin {
    @Inject(method = "loadLevel", at = @At("HEAD"))
    private void roe$attachAuxiliaryOwnership(CallbackInfo ci) {
        FixedCheckpointAux.attach((MinecraftServer) (Object) this);
    }

    @Inject(method = "stopServer", at = @At("RETURN"))
    private void roe$detachAuxiliaryOwnership(CallbackInfo ci) {
        FixedCheckpointAux.detach((MinecraftServer) (Object) this);
    }

    @Mixin(SavedDataStorage.class)
    public static abstract class Storage implements FixedCheckpointAux.StorageAccess {
        @Shadow @Final private Path dataFolder;
        @Shadow @Final private Map<SavedDataType<?>, Optional<SavedData>> cache;
        @Unique private volatile boolean roe$incompleteRead;

        @Override
        public Path roe$fixedDataFolder() {
            return dataFolder;
        }

        @Override
        public Map<SavedDataType<?>, Optional<SavedData>> roe$fixedDataCache() {
            return cache;
        }

        @Override
        public boolean roe$fixedReadFailed() {
            return roe$incompleteRead;
        }

        @Inject(method = "get", at = @At("HEAD"))
        private <T extends SavedData> void roe$observeCacheRead(SavedDataType<T> type, CallbackInfoReturnable<T> cir) {
            FixedCheckpointAux.verifySavedDataThread(dataFolder);
        }

        @Inject(method = "set", at = @At("HEAD"))
        private <T extends SavedData> void roe$observeCacheSet(SavedDataType<T> type, T value, CallbackInfo ci) {
            FixedCheckpointAux.verifySavedDataThread(dataFolder);
        }

        @WrapOperation(method = "readSavedData", at = @At(value = "INVOKE", target =
                "Lcom/mojang/serialization/DataResult;resultOrPartial(Ljava/util/function/Consumer;)Ljava/util/Optional;"))
        private Optional<?> roe$observePartialSavedDataRead(DataResult<?> result, Consumer<String> report,
                                                            Operation<Optional<?>> original) {
            if (result.error().isPresent()) {
                roe$incompleteRead = true;
            }
            return original.call(result, report);
        }

        @WrapOperation(method = "readSavedData", at = @At(value = "INVOKE", target =
                "Lorg/slf4j/Logger;error(Ljava/lang/String;Ljava/lang/Object;Ljava/lang/Object;)V"))
        private void roe$observeSavedDataReadFailure(Logger logger, String message, Object type, Object error,
                                                     Operation<Void> original) {
            roe$incompleteRead = true;
            original.call(logger, message, type, error);
        }
    }

    @Mixin(PlayerList.class)
    public interface PlayerFiles extends FixedCheckpointAux.PlayerFilesAccess {
        @Override
        @Accessor("stats")
        Map<UUID, ServerStatsCounter> roe$fixedStats();

        @Override
        @Accessor("advancements")
        Map<UUID, PlayerAdvancements> roe$fixedAdvancements();
    }

    @Mixin(ServerScoreboard.class)
    public interface Scoreboard extends FixedCheckpointAux.ScoreboardAccess {
        @Override
        @Invoker("store")
        ScoreboardSaveData.Packed roe$fixedScoreboard();
    }
}
