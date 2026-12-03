package dev.roe.carpet.addition.mixin.fixedcuo;

import dev.roe.carpet.addition.checkpoint.storage.FixedCuoChunkCommands;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Pseudo
@Mixin(targets = "carpet_cuo.command.ChunkCommand", remap = false)
public abstract class CuoChunkCommandMixin {
    @Inject(method = "register", at = @At("RETURN"))
    private static void roe$observeGuardedRegistration(CallbackInfo ci) {
        FixedCuoChunkCommands.onGuardedRegistration();
    }

    // Regen mutates holder maps before invoking removeChunk, so mark both native entry points.
    @Inject(method = {"removeChunk", "regenChunk"}, at = @At("HEAD"), require = 2)
    private static void roe$invalidateTerrainBaseline(ServerLevel level, ChunkPos chunk, CallbackInfo ci) {
        FixedCuoChunkCommands.beforeDirectMutation();
    }
}
