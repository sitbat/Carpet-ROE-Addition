package dev.roe.carpet.addition.mixin;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.ShulkerBoxBlock;
import net.minecraft.world.level.block.entity.ShulkerBoxBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

@Mixin(ShulkerBoxBlock.class)
public interface PeekShulkerBoxAccess {
    @Invoker("canOpen")
    static boolean roe$canOpen(BlockState state, Level level, BlockPos pos, ShulkerBoxBlockEntity shulker) {
        throw new AssertionError();
    }
}
