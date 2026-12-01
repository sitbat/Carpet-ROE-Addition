package dev.roe.carpet.addition.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.roe.carpet.addition.checkpoint.CheckpointRestart;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.world.level.TicketStorage;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(ServerChunkCache.class)
abstract class CheckpointChunkCacheMixin {
    @WrapOperation(method = "tick", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/TicketStorage;purgeStaleTickets(Lnet/minecraft/server/level/ChunkMap;)V"))
    private void roe$pauseTicketExpiration(TicketStorage storage, ChunkMap chunks, Operation<Void> original) {
        ServerChunkCache cache = (ServerChunkCache) (Object) this;
        MinecraftServer server = cache.getLevel().getServer();
        // Vanilla shutdown still has to drain short-lived tickets that are not deactivated.
        if (!server.isRunning() || !CheckpointRestart.isPaused(server)) {
            original.call(storage, chunks);
        }
    }
}
