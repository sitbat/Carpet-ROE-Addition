package dev.roe.carpet.addition.mixin;

import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.authlib.GameProfile;
import com.mojang.logging.LogUtils;
import dev.roe.carpet.addition.realplayer.RealPlayerSessions;
import net.minecraft.server.MinecraftServer;
import org.slf4j.Logger;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Pseudo
@Mixin(targets = "dev.dubhe.gugle.carpet.util.BotSpawnUtil", remap = false)
abstract class GcaFakeRecoveryMixin {
    @Unique private static final Logger roe$LOGGER = LogUtils.getLogger();

    @Inject(method = "spawnBot(Lnet/minecraft/server/MinecraftServer;Lnet/minecraft/server/level/ServerLevel;"
            + "Ldev/dubhe/gugle/carpet/entry/BotInfo;Lcom/mojang/authlib/GameProfile;"
            + "ZLcarpet/helpers/EntityPlayerActionPack;)Z", at = @At("HEAD"), cancellable = true, require = 0)
    private static void roe$protectPendingInventory(CallbackInfoReturnable<Boolean> cir,
                                                     @Local(argsOnly = true) MinecraftServer server,
                                                     @Local(argsOnly = true) GameProfile profile) {
        // Both command loads and resident restoration arrive with the final profile here.
        if (RealPlayerSessions.hasPendingRecovery(server, profile.id())) {
            roe$LOGGER.warn("Cannot load GCA bot {}: its UUID {} has pending inventory recovery.", profile.name(), profile.id());
            cir.setReturnValue(false);
        }
    }
}
