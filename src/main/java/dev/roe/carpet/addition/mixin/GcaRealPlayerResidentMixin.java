package dev.roe.carpet.addition.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.roe.carpet.addition.realplayer.RealPlayerSessions;
import java.util.List;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.players.PlayerList;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;

@Pseudo
@Mixin(targets = "dev.dubhe.gugle.carpet.tools.player.FakePlayerResident", remap = false)
abstract class GcaRealPlayerResidentMixin {
    @WrapOperation(method = "save", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/players/PlayerList;getPlayers()Ljava/util/List;"), require = 0)
    private List<ServerPlayer> roe$excludeInventorySessions(PlayerList playerList, Operation<List<ServerPlayer>> original) {
        return original.call(playerList).stream().filter(player -> !RealPlayerSessions.isManaged(player)).toList();
    }
}
