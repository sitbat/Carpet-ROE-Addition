package dev.roe.carpet.addition.verify.mixin;

import dev.roe.carpet.addition.verify.ServerVerification;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.item.PrimedTnt;
import net.minecraft.world.level.Level;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(PrimedTnt.class)
abstract class TntProbe {
    @Inject(method = "<init>(Lnet/minecraft/world/level/Level;DDDLnet/minecraft/world/entity/LivingEntity;)V",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/Level;getRandom()Lnet/minecraft/util/RandomSource;"))
    private void roeVerification$seedPriming(Level level, double x, double y, double z, LivingEntity owner, CallbackInfo callback) {
        ServerVerification.seedPriming(level, x, y, z);
    }

    @Inject(method = "explode", at = @At("HEAD"))
    private void roeVerification$tntExploded(CallbackInfo callback) {
        ServerVerification.tnt((PrimedTnt) (Object) this, "tnt_explode");
    }
}
