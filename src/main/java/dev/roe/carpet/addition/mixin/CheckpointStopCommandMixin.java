package dev.roe.carpet.addition.mixin;

import com.mojang.brigadier.context.CommandContext;
import dev.roe.carpet.addition.checkpoint.CheckpointRestart;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.server.commands.StopCommand;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(StopCommand.class)
abstract class CheckpointStopCommandMixin {
    @Inject(method = "lambda$register$0", at = @At("HEAD"), cancellable = true)
    private static void roe$routeStop(CommandContext<CommandSourceStack> context, CallbackInfoReturnable<Integer> cir) {
        Integer result = CheckpointRestart.interceptVanillaStop(context.getSource());
        if (result != null) {
            cir.setReturnValue(result);
        }
    }
}
