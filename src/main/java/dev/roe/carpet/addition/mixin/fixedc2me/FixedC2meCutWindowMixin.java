package dev.roe.carpet.addition.mixin.fixedc2me;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import dev.roe.carpet.addition.checkpoint.storage.FixedC2meActiveTerrain;
import net.minecraft.world.level.lighting.LayerLightSectionStorage;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

final class FixedC2meCutWindowMixin {
    @Pseudo
    @Mixin(targets = "com.ishland.flowsched.scheduler.ItemHolder", remap = false)
    static class ChunkAction {
        @Inject(method = "submitAction", at = @At("HEAD"))
        private void roe$beginTrackedAction(CallbackInfo ci) {
            FixedC2meActiveTerrain.beginChunkAction();
        }

        @Inject(method = "finishAction", at = @At("RETURN"))
        private void roe$finishTrackedAction(CallbackInfo ci) {
            FixedC2meActiveTerrain.endChunkAction();
        }
    }

    @Mixin(LayerLightSectionStorage.class)
    static class LightPublication {
        @WrapMethod(method = "swapSectionMap")
        private void roe$trackLightPublication(Operation<Void> original) {
            FixedC2meActiveTerrain.beginLightPublication();
            try {
                original.call();
            } finally {
                FixedC2meActiveTerrain.endLightPublication();
            }
        }
    }
}
