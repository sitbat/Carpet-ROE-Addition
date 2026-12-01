package dev.roe.carpet.addition.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.brigadier.CommandDispatcher;
import dev.roe.carpet.addition.checkpoint.CheckpointRestart;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.server.MinecraftServer;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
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
        @Shadow @Final private MinecraftServer server;

        @Inject(method = "save", at = @At("HEAD"), cancellable = true, require = 0)
        private void roe$preserveResidentListOnRecovery(CallbackInfo ci) {
            if (CheckpointRestart.isRecovering(server)) {
                ci.cancel();
            }
        }
    }
}
