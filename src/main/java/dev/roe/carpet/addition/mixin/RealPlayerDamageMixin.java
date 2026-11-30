package dev.roe.carpet.addition.mixin;

import dev.roe.carpet.addition.realplayer.RealPlayerSessions;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(ServerPlayer.class)
abstract class RealPlayerDamageMixin {
    @Inject(method = "hurtServer", at = @At("HEAD"), cancellable = true)
    private void roe$preventRealPlayerDamage(ServerLevel level, DamageSource source, float amount,
            CallbackInfoReturnable<Boolean> callback) {
        if (RealPlayerSessions.isManaged((ServerPlayer) (Object) this)) {
            callback.setReturnValue(false);
        }
    }

    @Inject(method = "startRiding", at = @At("HEAD"), cancellable = true)
    private void roe$preventRealPlayerMounting(Entity vehicle, boolean force, boolean sendEventAndTriggers,
            CallbackInfoReturnable<Boolean> callback) {
        if (RealPlayerSessions.isManaged((ServerPlayer) (Object) this)) {
            callback.setReturnValue(false);
        }
    }

    @Inject(method = "doTick", at = @At("HEAD"))
    private void roe$clearRealPlayerMomentum(CallbackInfo callback) {
        ServerPlayer player = (ServerPlayer) (Object) this;
        if (RealPlayerSessions.isManaged(player)) {
            player.setDeltaMovement(Vec3.ZERO);
        }
    }
}
