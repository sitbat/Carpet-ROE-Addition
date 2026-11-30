package dev.roe.carpet.addition.mixin;

import dev.roe.carpet.addition.realplayer.RealPlayerSessions;
import net.minecraft.server.MinecraftServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(value = MinecraftServer.class, priority = 1200)
abstract class RealPlayerShutdownMixin {
    @Inject(method = "stopServer", at = @At("HEAD"))
    private void roe$closeInventorySessions(CallbackInfo ci) {
        RealPlayerSessions.closeBeforeShutdown((MinecraftServer) (Object) this);
    }
}
