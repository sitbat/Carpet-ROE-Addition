package dev.roe.carpet.addition.mixin.fixedc2me;

import dev.roe.carpet.addition.checkpoint.storage.FixedC2meActiveTerrain;
import net.minecraft.world.level.chunk.ChunkAccess;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

final class FixedScalableLuxCutMixin {
    @Pseudo
    @Mixin(targets = "ca.spottedleaf.starlight.common.light.StarLightInterface", remap = false)
    static class Task {
        @Inject(method = {"handleUpdateInternal", "lambda$schedulePropagation0$0"}, at = @At("HEAD"), require = 2)
        private void roe$beginWholeUpdate(CallbackInfo ci) {
            FixedC2meActiveTerrain.beginLightPublication();
        }

        @Inject(method = {"handleUpdateInternal", "lambda$schedulePropagation0$0"}, at = @At("RETURN"), require = 2)
        private void roe$endWholeUpdate(CallbackInfo ci) {
            FixedC2meActiveTerrain.endLightPublication();
        }
    }

    @Pseudo
    @Mixin(targets = "ca.spottedleaf.starlight.common.util.SaveUtil", remap = false)
    static class Load {
        @Inject(method = "loadVanillaLightHook", at = @At("HEAD"))
        private static void roe$beginNativeLightLoad(CallbackInfo ci) {
            FixedC2meActiveTerrain.beginLightPublication();
        }

        @Inject(method = "loadVanillaLightHook", at = @At("RETURN"))
        private static void roe$endNativeLightLoad(CallbackInfo ci) {
            FixedC2meActiveTerrain.endLightPublication();
        }
    }

    @Pseudo
    @Mixin(targets = "ca.spottedleaf.starlight.common.light.SWMRNibbleArray", remap = false)
    static class Nibble {
        @Inject(method = "updateVisible", at = @At("HEAD"))
        private void roe$beginNibble(CallbackInfoReturnable<Boolean> cir) {
            FixedC2meActiveTerrain.beginLightPublication();
        }

        @Inject(method = "updateVisible", at = @At("RETURN"))
        private void roe$endNibble(CallbackInfoReturnable<Boolean> cir) {
            FixedC2meActiveTerrain.endLightPublication();
        }
    }

    @Mixin(value = ChunkAccess.class, priority = 900, remap = false)
    static class ChunkArrays {
        @Inject(method = {"scalablelux$setBlockNibbles", "scalablelux$setSkyNibbles"}, at = @At("HEAD"), require = 2)
        private void roe$beginArrayReplacement(CallbackInfo ci) {
            FixedC2meActiveTerrain.beginLightPublication();
        }

        @Inject(method = {"scalablelux$setBlockNibbles", "scalablelux$setSkyNibbles"}, at = @At("RETURN"), require = 2)
        private void roe$endArrayReplacement(CallbackInfo ci) {
            FixedC2meActiveTerrain.endLightPublication();
        }
    }
}
