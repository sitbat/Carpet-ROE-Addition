package dev.roe.carpet.addition.mixin;

import carpet.patches.EntityPlayerMPFake;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.brigadier.exceptions.SimpleCommandExceptionType;
import dev.roe.carpet.addition.realplayer.RealPlayerSessions;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.player.Player;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Pseudo
@Mixin(targets = "boat.carpetorgaddition.util.CommandUtils", remap = false)
abstract class OrgRealPlayerControlMixin {
    @Inject(method = "requireFakePlayer", at = @At("HEAD"), require = 0)
    private static void roe$guardRealPlayerActions(Player player, CallbackInfoReturnable<EntityPlayerMPFake> callback)
            throws CommandSyntaxException {
        if (player instanceof EntityPlayerMPFake fake && RealPlayerSessions.isManaged(fake)) {
            throw new SimpleCommandExceptionType(
                    Component.literal("Use the real-player command to close this inventory session.")).create();
        }
    }
}
