package dev.roe.carpet.addition.mixin;

import carpet.patches.EntityPlayerMPFake;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.roe.carpet.addition.CarpetRoeSettings;
import java.util.List;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.players.PlayerList;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(PlayerList.class)
abstract class PlayerListMixin {
    @WrapOperation(method = "canPlayerLogin", at = @At(value = "INVOKE", target = "Ljava/util/List;size()I"))
    private int roe$countPlayersForLogin(List<ServerPlayer> players, Operation<Integer> original) {
        if (!CarpetRoeSettings.excludeFakePlayersFromPlayerLimit) {
            return original.call(players);
        }

        int realPlayers = 0;
        for (ServerPlayer player : players) {
            if (!(player instanceof EntityPlayerMPFake)) {
                realPlayers++;
            }
        }
        return realPlayers;
    }
}
