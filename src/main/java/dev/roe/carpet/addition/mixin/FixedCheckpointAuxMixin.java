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
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.players.PlayerList;
import net.minecraft.stats.ServerStatsCounter;
import net.minecraft.world.entity.SpawnPlacementTypes;
import net.minecraft.world.level.LevelReader;
import net.minecraft.world.level.border.WorldBorder;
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
        @Unique private volatile WorldBorder roe$spawnBorder;

        @Override
        public WorldBorder roe$worldgenSpawnBorder() {
            return roe$spawnBorder;
        }

        @Override
        public void roe$trackWorldgenSpawnBorder(WorldBorder border) {
            roe$spawnBorder = border;
        }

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
            FixedCheckpointAux.verifySavedDataThread(dataFolder, type, "get");
        }

        @Inject(method = "set", at = @At("HEAD"))
        private <T extends SavedData> void roe$observeCacheSet(SavedDataType<T> type, T value, CallbackInfo ci) {
            FixedCheckpointAux.verifySavedDataThread(dataFolder, type, "set");
        }

        @Inject(method = "set", at = @At("RETURN"))
        private <T extends SavedData> void roe$invalidateReplacedSpawnBorder(SavedDataType<T> type, T value, CallbackInfo ci) {
            if (type == WorldBorder.TYPE) {
                roe$spawnBorder = null;
            }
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

    @Mixin(ServerLevel.class)
    public static abstract class WorldgenBorderOwner {
        @Inject(method = "<init>", at = @At("RETURN"))
        private void roe$initializeSpawnBounds(CallbackInfo ci) {
            var level = (ServerLevel) (Object) this;
            if (FixedCheckpointAux.forServer(level.getServer()) != null && level.getServer().isSameThread()) {
                // Fresh worlds can generate their initial spawn before the server sets the maximum border size.
                level.getWorldBorder();
            }
        }

        @Inject(method = "getWorldBorder", at = @At("RETURN"))
        private void roe$trackSpawnBounds(CallbackInfoReturnable<WorldBorder> cir) {
            var level = (ServerLevel) (Object) this;
            var owner = FixedCheckpointAux.forServer(level.getServer());
            if (owner != null && level.getServer().isSameThread()) {
                var access = (FixedCheckpointAux.StorageAccess) level.getDataStorage();
                if (access.roe$worldgenSpawnBorder() == null) {
                    var border = (FixedCheckpointAux.SpawnBorderAccess) cir.getReturnValue();
                    border.roe$trackSpawnBounds(owner);
                    access.roe$trackWorldgenSpawnBorder(border.roe$spawnBoundsView());
                }
            }
        }
    }

    @Mixin(WorldBorder.class)
    public static abstract class WorldgenBorderImage implements FixedCheckpointAux.SpawnBorderAccess {
        @Unique private volatile FixedCheckpointAux.SpawnBorderView roe$spawnBounds;

        @Override
        public WorldBorder roe$spawnBoundsView() {
            return roe$spawnBounds;
        }

        @Override
        public void roe$trackSpawnBounds(FixedCheckpointAux aux) {
            if (roe$spawnBounds == null) {
                roe$spawnBounds = new FixedCheckpointAux.SpawnBorderView(aux, (WorldBorder) (Object) this);
            }
        }

        @Inject(method = {"setCenter", "setSize", "lerpSizeBetween", "setAbsoluteMaxSize", "tick"}, at = @At("RETURN"))
        private void roe$publishSpawnBounds(CallbackInfo ci) {
            if (roe$spawnBounds != null) {
                roe$spawnBounds.publish((WorldBorder) (Object) this);
            }
        }
    }

    @Mixin(targets = "net.minecraft.world.entity.SpawnPlacementTypes$1")
    public static abstract class WorldgenSpawnBorderRead {
        @WrapOperation(method = "isSpawnPositionOk", at = @At(value = "INVOKE", target =
                "Lnet/minecraft/world/level/LevelReader;getWorldBorder()Lnet/minecraft/world/level/border/WorldBorder;"))
        private WorldBorder roe$spawnBorderOnWorker(LevelReader reader, Operation<WorldBorder> original) {
            var border = FixedCheckpointAux.worldgenSpawnBorder(reader);
            return border == null ? original.call(reader) : border;
        }
    }

    @Mixin(SpawnPlacementTypes.class)
    public interface WorldgenWaterLavaBorderRead {
        @WrapOperation(method = {"lambda$static$1", "lambda$static$2"}, require = 2,
                at = @At(value = "INVOKE", target =
                "Lnet/minecraft/world/level/LevelReader;getWorldBorder()Lnet/minecraft/world/level/border/WorldBorder;"))
        private static WorldBorder roe$aquaticSpawnBorderOnWorker(LevelReader reader, Operation<WorldBorder> original) {
            var border = FixedCheckpointAux.worldgenSpawnBorder(reader);
            return border == null ? original.call(reader) : border;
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
