package dev.roe.carpet.addition.verify.mixin;

import dev.roe.carpet.addition.verify.ServerVerification;
import dev.roe.carpet.addition.verify.FixedC2meTerrainProbe;
import net.minecraft.server.MinecraftServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(MinecraftServer.class)
abstract class MinecraftServerProbe {
    @Inject(method = "tickServer", at = @At("HEAD"))
    private void roeVerification$beginTick(CallbackInfo callback) {
        ServerVerification.begin((MinecraftServer) (Object) this);
    }

    @Inject(method = "tickChildren", at = @At("HEAD"))
    private void roeVerification$beforeWorlds(CallbackInfo callback) {
        ServerVerification.beforeWorlds();
    }

    @Inject(method = "tickServer", at = @At("RETURN"))
    private void roeVerification$endTick(CallbackInfo callback) {
        ServerVerification.end((MinecraftServer) (Object) this);
    }

    @Inject(method = "runServer", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/MinecraftServer;waitUntilNextTick()V", shift = At.Shift.AFTER))
    private void roeVerification$terrainBoundary(CallbackInfo callback) {
        FixedC2meTerrainProbe.boundary((MinecraftServer) (Object) this);
    }
}
