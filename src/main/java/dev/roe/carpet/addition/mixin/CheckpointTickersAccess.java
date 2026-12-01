package dev.roe.carpet.addition.mixin;

import java.util.List;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.TickingBlockEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(Level.class)
public interface CheckpointTickersAccess {
    @Accessor("blockEntityTickers")
    List<TickingBlockEntity> roe$blockEntityTickers();

    @Accessor("pendingBlockEntityTickers")
    List<TickingBlockEntity> roe$pendingBlockEntityTickers();

    @Accessor("randValue")
    int roe$randomBlockPosition();

    @Accessor("randValue")
    void roe$setRandomBlockPosition(int value);
}
