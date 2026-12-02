package dev.roe.carpet.addition.mixin;

import carpet.CarpetSettings;
import carpet.patches.EntityPlayerMPFake;
import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.authlib.GameProfile;
import dev.roe.carpet.addition.realplayer.RealPlayerSessions;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(value = EntityPlayerMPFake.class, remap = false)
abstract class CarpetFakeRecoveryMixin {
    @Inject(method = "lambda$createFake$0", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/players/PlayerList;placeNewPlayer(Lnet/minecraft/network/Connection;Lnet/minecraft/server/level/ServerPlayer;Lnet/minecraft/server/network/CommonListenerCookie;)V"),
            cancellable = true)
    private static void roe$protectPendingInventory(String spawningName, GameProfile requestedProfile,
                                                    MinecraftServer server, ServerLevel level, Vec3 position,
                                                    double yaw, double pitch, GameType gameMode,
                                                    ResourceKey<Level> dimension, boolean flying,
                                                    GameProfile resolvedProfile, Throwable resolutionFailure,
                                                    CallbackInfo ci, @Local EntityPlayerMPFake fake) {
        // The async spawn has finalized the UUID and cleared Carpet's spawning flag at this point.
        if (RealPlayerSessions.hasPendingRecovery(server, fake.getUUID())) {
            CarpetSettings.LOG.warn("Cannot spawn fake player {}: its UUID {} has pending inventory recovery.",
                    fake.getPlainTextName(), fake.getUUID());
            ci.cancel();
        }
    }
}
