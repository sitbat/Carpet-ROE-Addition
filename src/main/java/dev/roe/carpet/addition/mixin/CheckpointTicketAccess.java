package dev.roe.carpet.addition.mixin;

import java.util.function.BiConsumer;
import net.minecraft.server.level.Ticket;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.TicketStorage;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

@Mixin(TicketStorage.class)
public interface CheckpointTicketAccess {
    @Invoker("forEachTicket")
    void roe$forEachTicket(BiConsumer<ChunkPos, Ticket> action);
}
