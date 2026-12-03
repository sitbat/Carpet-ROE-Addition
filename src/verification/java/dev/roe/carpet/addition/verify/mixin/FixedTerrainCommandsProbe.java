package dev.roe.carpet.addition.verify.mixin;

import dev.roe.carpet.addition.verify.FixedC2meTerrainProbe;
import net.minecraft.commands.CommandBuildContext;
import net.minecraft.commands.Commands;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Commands.class)
abstract class FixedTerrainCommandsProbe {
    @Inject(method = "<init>", at = @At("RETURN"))
    private void roe$register(Commands.CommandSelection selection, CommandBuildContext context, CallbackInfo callback) {
        FixedC2meTerrainProbe.register(((Commands) (Object) this).getDispatcher());
    }
}
