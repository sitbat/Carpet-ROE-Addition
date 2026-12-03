package dev.roe.carpet.addition.mixin;

import carpet.helpers.EntityPlayerActionPack;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.authlib.GameProfile;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.logging.LogUtils;
import dev.roe.carpet.addition.checkpoint.CheckpointRestart;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;
import org.slf4j.Logger;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Pseudo
@Mixin(targets = "dev.dubhe.gugle.carpet.util.BotSpawnUtil", remap = false)
abstract class CheckpointGcaStartupMixin {
    @WrapOperation(method = "applyAction", at = @At(value = "INVOKE",
            target = "Lcom/mojang/brigadier/CommandDispatcher;execute(Ljava/lang/String;Ljava/lang/Object;)I"), require = 0)
    private static int roe$skipGcaStartupCommand(CommandDispatcher<?> dispatcher, String command,
                                                 Object source, Operation<Integer> original) {
        if (source instanceof CommandSourceStack context && CheckpointRestart.isPaused(context.getServer())) {
            return 0;
        }
        return original.call(dispatcher, command, source);
    }

    @Pseudo
    @Mixin(targets = "dev.dubhe.gugle.carpet.tools.player.FakePlayerResident", remap = false, priority = 1300)
    public static abstract class ResidentSaveGate {
        @Unique private static final Logger roe$LOGGER = LogUtils.getLogger();
        @Shadow @Final private MinecraftServer server;

        @Inject(method = "save", at = @At("HEAD"), cancellable = true, require = 0)
        private void roe$preserveResidentListOnRecovery(CallbackInfo ci) {
            if (CheckpointRestart.isRecovering(server)) {
                ci.cancel();
            }
        }

        @WrapOperation(method = "load", at = @At(value = "INVOKE", target = "Ldev/dubhe/gugle/carpet/util/BotSpawnUtil;"
                + "spawnBot(Lnet/minecraft/server/MinecraftServer;Ldev/dubhe/gugle/carpet/entry/BotInfo;Z)Z"), require = 0)
        private boolean roe$preserveOfflineResidentProfile(MinecraftServer target, @Coerce Object resident,
                                                          boolean reloadAction, Operation<Boolean> original) {
            if (!CheckpointRestart.isRecovering(target) || !FabricLoader.getInstance().getModContainer("gca")
                    .map(mod -> "2.12.10-mc26.3+build.105".equals(mod.getMetadata().getVersion().getFriendlyString()))
                    .orElse(false)) {
                return original.call(target, resident, reloadAction);
            }
            try {
                Class<?> info = resident.getClass();
                String name = (String) info.getMethod("name").invoke(resident);
                @SuppressWarnings("unchecked")
                var dimension = (ResourceKey<Level>) info.getMethod("dimension").invoke(resident);
                var pos = (Vec3) info.getMethod("pos").invoke(resident);
                var mode = (GameType) info.getMethod("mode").invoke(resident);
                var id = CheckpointRestart.claimOfflineGcaResident(target, name, dimension.identifier().toString(), pos, mode);
                if (id != null) {
                    var utility = Class.forName("dev.dubhe.gugle.carpet.util.BotSpawnUtil", false, info.getClassLoader());
                    var spawn = utility.getMethod("spawnBot", MinecraftServer.class, ServerLevel.class, info, GameProfile.class,
                            boolean.class, EntityPlayerActionPack.class);
                    boolean loaded = (boolean) spawn.invoke(null, target, target.getLevel(dimension), resident,
                            new GameProfile(id, name), reloadAction, null);
                    if (loaded) {
                        roe$LOGGER.info("Restored checkpoint GCA resident {} with its saved offline UUID", name);
                    }
                    return loaded;
                }
            } catch (ReflectiveOperationException | RuntimeException error) {
                roe$LOGGER.warn("Could not restore the checkpoint GCA resident profile", error);
                return false;
            }
            return original.call(target, resident, reloadAction);
        }
    }
}
