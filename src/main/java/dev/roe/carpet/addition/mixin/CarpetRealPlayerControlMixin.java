package dev.roe.carpet.addition.mixin;

import carpet.commands.PlayerCommand;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.mojang.brigadier.context.CommandContext;
import dev.roe.carpet.addition.realplayer.RealPlayerSessions;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

@Mixin(value = PlayerCommand.class, remap = false)
abstract class CarpetRealPlayerControlMixin {
    @Shadow
    private static ServerPlayer getPlayer(CommandContext<CommandSourceStack> context) {
        throw new AssertionError();
    }

    @WrapMethod(method = "cantManipulate")
    private static boolean roe$guardRealPlayerControls(
            CommandContext<CommandSourceStack> context, Operation<Boolean> original) {
        ServerPlayer target = getPlayer(context);
        if (target != null && RealPlayerSessions.isManaged(target)) {
            context.getSource().sendFailure(Component.literal("Use the real-player command to close this inventory session."));
            return true;
        }
        return original.call(context);
    }
}
