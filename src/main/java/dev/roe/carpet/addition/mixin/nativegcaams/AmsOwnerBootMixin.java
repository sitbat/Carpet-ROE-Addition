package dev.roe.carpet.addition.mixin.nativegcaams;

import dev.roe.carpet.addition.checkpoint.storage.GcaAmsOwners;
import net.minecraft.server.MinecraftServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Pseudo
@Mixin(targets = "carpetamsaddition.config.LoadConfigFromJson", remap = false)
abstract class AmsOwnerBootMixin {
    @Inject(method = "load", at = @At("HEAD"))
    private static void roe$bindBeforeNativeDecode(MinecraftServer server, CallbackInfo callback) {
        GcaAmsOwners.attach(server);
    }
}
