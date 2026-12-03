package dev.roe.carpet.addition.mixin.fixedc2me;

import dev.roe.carpet.addition.checkpoint.storage.FixedC2meTerrain;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ImposterProtoChunk;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.ProtoChunk;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

final class FixedC2mePublicationMixin {
    private static final String SET = "Ljava/util/concurrent/atomic/AtomicReference;set(Ljava/lang/Object;)V";

    @Pseudo
    @Mixin(targets = "com.ishland.c2me.rewrites.chunksystem.common.statuses.VanillaWorldGenerationDelegate", remap = false)
    static class Generation {
        @Inject(method = {"lambda$upgradeToThis$2", "lambda$upgradeToThis$6"},
                at = @At(value = "INVOKE", target = SET, shift = At.Shift.AFTER), require = 2)
        private void roe$phasePublished(@Coerce Object context, ChunkAccess chunk, Throwable failure,
                                         CallbackInfo callback) {
            FixedC2meTerrain.onPublication(context, "generation");
        }
    }

    @Pseudo
    @Mixin(targets = "com.ishland.c2me.rewrites.chunksystem.common.statuses.ServerAccessible", remap = false)
    static class Full {
        @Inject(method = "upgrade0", at = @At(value = "INVOKE", target = SET, shift = At.Shift.AFTER))
        private void roe$fullPublished(@Coerce Object context, ProtoChunk proto, LevelChunk chunk,
                                       ImposterProtoChunk wrapped, CallbackInfo callback) {
            FixedC2meTerrain.onPublication(context, "full");
        }

        @Inject(method = "lambda$downgradeFromThis$0", at = @At(value = "INVOKE", target = SET, shift = At.Shift.AFTER))
        private void roe$fullDropped(@Coerce Object context, ChunkAccess chunk, @Coerce Object state,
                                     CallbackInfo callback) {
            FixedC2meTerrain.onPublication(context, "full-downgrade");
        }
    }
}
