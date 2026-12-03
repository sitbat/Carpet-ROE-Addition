package dev.roe.carpet.addition.verify.mixin;

import dev.roe.carpet.addition.verify.FixedC2meTerrainProbe;
import java.util.concurrent.CompletionStage;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Pseudo
@Mixin(targets = "com.ishland.c2me.rewrites.chunksystem.common.statuses.ReadFromDisk", remap = false)
abstract class FixedTerrainCancellationProbe {
    @Inject(method = "syncWithLightEngine", at = @At("RETURN"), cancellable = true, require = 0)
    private void roe$holdLightFence(@Coerce Object context, CallbackInfoReturnable<CompletionStage<?>> callback) {
        var original = callback.getReturnValue();
        var guarded = FixedC2meTerrainProbe.holdLightFence(context, original);
        if (guarded != original) {
            callback.setReturnValue(guarded);
        }
    }
}
