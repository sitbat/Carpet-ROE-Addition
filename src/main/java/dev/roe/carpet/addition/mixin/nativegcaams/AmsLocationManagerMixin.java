package dev.roe.carpet.addition.mixin.nativegcaams;

import dev.roe.carpet.addition.checkpoint.storage.GcaAmsOwners;
import net.minecraft.server.MinecraftServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Pseudo
@Mixin(targets = "carpetamsaddition.helpers.rule.commandLocationTag.LocationTagManager", remap = false)
abstract class AmsLocationManagerMixin {
    @Shadow(remap = false) private static boolean available;
    @Shadow(remap = false) private static MinecraftServer server;
    @Shadow(remap = false) public static boolean isEnabled() { throw new AssertionError(); }

    @Inject(method = "loadFromJson", at = @At("RETURN"))
    private static void roe$verifyNativeManager(MinecraftServer owner, CallbackInfo callback) {
        GcaAmsOwners.locationManagerAttached(owner, available);
    }

    @Inject(method = {"chunkLoaded", "changed"}, at = @At("HEAD"))
    private static void roe$guardIndexThread(CallbackInfo callback) {
        if (available && isEnabled() && server != null && !server.isSameThread()) {
            GcaAmsOwners.offThreadLocationMutation(server);
        }
    }
}
