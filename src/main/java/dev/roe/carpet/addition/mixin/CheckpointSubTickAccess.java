package dev.roe.carpet.addition.mixin;

import net.minecraft.world.level.Level;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(Level.class)
public interface CheckpointSubTickAccess {
    @Accessor("subTickCount")
    long roe$subTickCount();

    @Accessor("subTickCount")
    void roe$setSubTickCount(long subTickCount);
}
