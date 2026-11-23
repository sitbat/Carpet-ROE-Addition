package dev.roe.carpet.addition.verify.mixin;

import dev.roe.carpet.addition.verify.ServerVerification;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.piston.PistonMovingBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(PistonMovingBlockEntity.class)
abstract class PistonProbe {
    @Inject(method = "tick", at = @At("HEAD"))
    private static void roeVerification$piston(Level level, BlockPos pos, BlockState state,
                                               PistonMovingBlockEntity piston, CallbackInfo callback) {
        ServerVerification.piston(level, pos, piston);
    }
}
