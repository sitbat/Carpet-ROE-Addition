package dev.roe.carpet.addition.mixin;

import dev.roe.carpet.addition.checkpoint.CheckpointLevelState;
import net.minecraft.server.level.TicketType;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(TicketType.class)
abstract class CheckpointTicketTypeMixin {
    @Shadow
    private static TicketType register(String id, long timeout, int flags) {
        throw new AssertionError();
    }

    @Inject(method = "<clinit>", at = @At("TAIL"))
    private static void roe$registerCheckpointTicket(CallbackInfo ci) {
        CheckpointLevelState.setBootstrapTicket(register("carpet_roe_addition:checkpoint_bootstrap", 200,
                TicketType.FLAG_LOADING | TicketType.FLAG_SIMULATION | TicketType.FLAG_KEEP_DIMENSION_ACTIVE));
    }
}
