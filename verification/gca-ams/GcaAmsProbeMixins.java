package dev.roe.fixture.gcaams.mixin;

import dev.roe.carpet.addition.checkpoint.storage.GcaAmsOwners;
import dev.roe.fixture.gcaams.GcaAmsProbe;
import net.minecraft.commands.Commands;
import net.minecraft.server.MinecraftServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

final class GcaAmsProbeMixins {
    @Mixin(Commands.class)
    static class Command {
        @Inject(method = "<init>", at = @At("RETURN"))
        private void roe$register(CallbackInfo callback) {
            GcaAmsProbe.register(((Commands) (Object) this).getDispatcher());
        }
    }

    @Mixin(MinecraftServer.class)
    static class Server {
        @Inject(method = "loadLevel", at = @At("HEAD"))
        private void roe$attach(CallbackInfo callback) {
            if (Boolean.getBoolean("roe.fixture.gcaams.bootstrap")) {
                GcaAmsOwners.attach((MinecraftServer) (Object) this);
            }
        }

        @Inject(method = "runServer", at = @At(value = "INVOKE",
                target = "Lnet/minecraft/server/MinecraftServer;waitUntilNextTick()V", shift = At.Shift.AFTER))
        private void roe$atBoundary(CallbackInfo callback) {
            GcaAmsProbe.atBoundary((MinecraftServer) (Object) this);
        }

        @Inject(method = "stopServer", at = @At("RETURN"))
        private void roe$detach(CallbackInfo callback) {
            if (Boolean.getBoolean("roe.fixture.gcaams.bootstrap")) {
                GcaAmsOwners.detach((MinecraftServer) (Object) this);
            }
        }
    }
}
