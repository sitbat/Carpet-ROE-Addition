package dev.roe.carpet.addition.verify.mixin;

import dev.roe.carpet.addition.verify.ServerVerification;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(Level.class)
abstract class LevelProbe {
    @Inject(method = "setBlock(Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;II)Z",
            at = @At("RETURN"))
    private void roeVerification$blockChanged(BlockPos pos, BlockState state, int flags, int recursion,
                                               CallbackInfoReturnable<Boolean> callback) {
        if (callback.getReturnValueZ()) {
            ServerVerification.blockChange((Level) (Object) this, pos, state);
        }
    }
}
