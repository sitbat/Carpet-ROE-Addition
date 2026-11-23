package dev.roe.carpet.addition.verify.mixin;

import dev.roe.carpet.addition.verify.ServerVerification;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.PrimedTnt;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(ServerLevel.class)
abstract class ServerLevelProbe {
    @Inject(method = "addFreshEntity", at = @At("RETURN"))
    private void roeVerification$tntAdded(Entity entity, CallbackInfoReturnable<Boolean> callback) {
        if (callback.getReturnValueZ() && entity instanceof PrimedTnt tnt) {
            ServerVerification.tnt(tnt, "tnt_spawn");
        }
    }
}
