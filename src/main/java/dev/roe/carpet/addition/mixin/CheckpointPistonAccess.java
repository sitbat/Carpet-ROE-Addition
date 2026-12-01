package dev.roe.carpet.addition.mixin;

import net.minecraft.world.level.block.piston.PistonMovingBlockEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(PistonMovingBlockEntity.class)
public interface CheckpointPistonAccess {
    @Accessor("progress")
    float roe$progress();

    @Accessor("progress")
    void roe$setProgress(float progress);

    @Accessor("progressO")
    float roe$previousProgress();

    @Accessor("progressO")
    void roe$setPreviousProgress(float progress);

    @Accessor("lastTicked")
    void roe$setLastTicked(long tick);

    @Accessor("deathTicks")
    int roe$deathTicks();

    @Accessor("deathTicks")
    void roe$setDeathTicks(int ticks);
}
