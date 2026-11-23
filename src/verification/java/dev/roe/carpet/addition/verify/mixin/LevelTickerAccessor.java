package dev.roe.carpet.addition.verify.mixin;

import java.util.List;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.TickingBlockEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(Level.class)
public interface LevelTickerAccessor {
    @Accessor("blockEntityTickers")
    List<TickingBlockEntity> roeVerification$activeTickers();

    @Accessor("pendingBlockEntityTickers")
    List<TickingBlockEntity> roeVerification$pendingTickers();
}
