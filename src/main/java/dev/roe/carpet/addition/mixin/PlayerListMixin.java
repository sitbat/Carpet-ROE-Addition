package dev.roe.carpet.addition.mixin;

import carpet.patches.EntityPlayerMPFake;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.roe.carpet.addition.CarpetRoeSettings;
import dev.roe.carpet.addition.checkpoint.CheckpointRestart;
import dev.roe.carpet.addition.realplayer.RealPlayerSessions;
import java.net.SocketAddress;
import java.util.List;
import net.minecraft.network.Connection;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.players.NameAndId;
import net.minecraft.server.players.PlayerList;
import net.minecraft.server.players.UserNameToIdResolver;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(PlayerList.class)
abstract class PlayerListMixin {
    @WrapOperation(method = "canPlayerLogin", at = @At(value = "INVOKE", target = "Ljava/util/List;size()I"))
    private int roe$countPlayersForLogin(List<ServerPlayer> players, Operation<Integer> original,
                                         SocketAddress address, NameAndId login) {
        if (!CarpetRoeSettings.excludeFakePlayersFromPlayerLimit) {
            ServerPlayer replaced = RealPlayerSessions.joiningReplacement(login.id());
            int total = original.call(players);
            return replaced != null && players.contains(replaced) ? total - 1 : total;
        }

        int realPlayers = 0;
        for (ServerPlayer player : players) {
            if (!(player instanceof EntityPlayerMPFake)) {
                realPlayers++;
            }
        }
        return realPlayers;
    }

    @WrapOperation(method = "placeNewPlayer", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/players/UserNameToIdResolver;add(Lnet/minecraft/server/players/NameAndId;)V"))
    private void roe$cacheIncomingName(UserNameToIdResolver resolver, NameAndId profile, Operation<Void> original,
                                      Connection connection, ServerPlayer player) {
        if (!RealPlayerSessions.isManaged(player)) {
            original.call(resolver, profile);
        }
    }

    @Inject(method = "canPlayerLogin", at = @At("RETURN"), cancellable = true)
    private void roe$finishInventoryBeforeLogin(SocketAddress address, NameAndId profile,
                                                CallbackInfoReturnable<Component> cir) {
        if (cir.getReturnValue() != null) {
            return;
        }
        if (RealPlayerSessions.hasNameConflict(profile.name(), profile.id())) {
            cir.setReturnValue(Component.literal("That player name has an active inventory session."));
        } else if (!RealPlayerSessions.handOff(((PlayerList) (Object) this).getServer(), profile.id())) {
            cir.setReturnValue(Component.literal("Your inventory session could not be saved. Please contact a server administrator."));
        }
    }

    @Inject(method = "canPlayerLogin", at = @At("HEAD"), cancellable = true)
    private void roe$waitForCheckpointBeforeLogin(SocketAddress address, NameAndId profile,
                                                  CallbackInfoReturnable<Component> cir) {
        if (CheckpointRestart.isPaused(((PlayerList) (Object) this).getServer())) {
            cir.setReturnValue(Component.literal("The server is restoring a restart checkpoint. Please reconnect shortly."));
        }
    }

    @Inject(method = "save", at = @At("HEAD"), cancellable = true)
    private void roe$saveManagedInventory(ServerPlayer player, CallbackInfo ci) {
        MinecraftServer server = ((PlayerList) (Object) this).getServer();
        if (CheckpointRestart.isRecovering(server) || RealPlayerSessions.saveManaged(player)
                || (player instanceof EntityPlayerMPFake && RealPlayerSessions.hasPendingRecovery(server, player.getUUID()))) {
            ci.cancel();
        }
    }

    @Inject(method = "saveAll", at = @At("HEAD"))
    private void roe$settleCarriedItems(CallbackInfo ci) {
        RealPlayerSessions.settleCarriedItemsBeforeSave();
    }

    @Inject(method = "remove", at = @At("HEAD"), cancellable = true)
    private void roe$saveBeforeManagedRemoval(ServerPlayer player, CallbackInfo ci) {
        if (!RealPlayerSessions.prepareRemoval(player)) {
            ci.cancel();
        }
    }

    @Inject(method = "remove", at = @At("RETURN"))
    private void roe$forgetRemovedPlayer(ServerPlayer player, CallbackInfo ci) {
        RealPlayerSessions.forget(player);
    }
}
