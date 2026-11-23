package dev.roe.carpet.addition.verify.mixin;

import dev.roe.carpet.addition.verify.ServerVerification;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockBehaviour;
import net.minecraft.world.level.redstone.Orientation;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(BlockBehaviour.BlockStateBase.class)
abstract class BlockStateProbe {
    @Inject(method = "handleNeighborChanged", at = @At("HEAD"))
    private void roeVerification$neighbor(Level level, BlockPos pos, Block source, Orientation orientation,
                                          boolean moving, CallbackInfo callback) {
        ServerVerification.neighbor(level, pos, source, orientation, moving);
    }
}
