package dev.roe.carpet.addition.mixin;

import carpet.patches.EntityPlayerMPFake;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.brigadier.exceptions.SimpleCommandExceptionType;
import dev.roe.carpet.addition.realplayer.RealPlayerSessions;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;

@Pseudo
@Mixin(targets = "dev.dubhe.gugle.carpet.commands.BotCommand", remap = false)
abstract class GcaRealPlayerBotCommandMixin {
    @WrapOperation(method = "add", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/commands/arguments/EntityArgument;getPlayer("
                    + "Lcom/mojang/brigadier/context/CommandContext;Ljava/lang/String;)Lnet/minecraft/server/level/ServerPlayer;"),
            require = 0)
    private static ServerPlayer roe$preventSavingInventorySession(CommandContext<CommandSourceStack> context,
            String argument, Operation<ServerPlayer> original) throws CommandSyntaxException {
        ServerPlayer player = original.call(context, argument);
        if (RealPlayerSessions.isManaged(player)) {
            throw new SimpleCommandExceptionType(Component.literal("This player is in a temporary inventory session.")).create();
        }
        return player;
    }

    @WrapOperation(method = "groupUnloadBot", at = @At(value = "INVOKE",
            target = "Lcarpet/patches/EntityPlayerMPFake;kill(Lnet/minecraft/network/chat/Component;)V"), require = 0)
    private static void roe$preserveInventorySession(EntityPlayerMPFake player, Component reason, Operation<Void> original) {
        if (!RealPlayerSessions.isManaged(player)) {
            original.call(player, reason);
        }
    }
}
