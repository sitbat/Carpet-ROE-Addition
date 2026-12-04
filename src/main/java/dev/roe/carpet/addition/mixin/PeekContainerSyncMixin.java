package dev.roe.carpet.addition.mixin;

import dev.roe.carpet.addition.peek.PeekCompatibility;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.protocol.game.ClientboundBlockEntityDataPacket;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.DecoratedPotBlockEntity;
import net.minecraft.world.level.block.entity.ShulkerBoxBlockEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

@Mixin({ShulkerBoxBlockEntity.class, DecoratedPotBlockEntity.class})
abstract class PeekContainerSyncMixin implements PeekCompatibility.ContainerUpdates {
    @Unique private CompoundTag roe$lastPeekTag;
    @Unique private long roe$lastPeekRevision;

    @Override
    public void roe$syncPeek() {
        BlockEntity container = (BlockEntity) (Object) this;
        if (container.isRemoved() || !(container.getLevel() instanceof ServerLevel level)
                || !level.getServer().isSameThread()
                || !(container.getUpdatePacket() instanceof ClientboundBlockEntityDataPacket packet)) {
            return;
        }
        long revision = PeekCompatibility.revision();
        CompoundTag tag = packet.getTag();
        if (revision == roe$lastPeekRevision && tag.equals(roe$lastPeekTag)) {
            return;
        }
        roe$lastPeekTag = tag;
        roe$lastPeekRevision = revision;
        ChunkPos chunk = ChunkPos.containing(container.getBlockPos());
        for (var player : level.getChunkSource().chunkMap.getPlayers(chunk, false)) {
            player.connection.send(packet);
        }
    }
}
