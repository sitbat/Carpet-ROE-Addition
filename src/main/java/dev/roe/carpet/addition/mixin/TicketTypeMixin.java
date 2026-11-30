package dev.roe.carpet.addition.mixin;

import dev.roe.carpet.addition.AmsNoteBlockTickets;
import dev.roe.carpet.addition.CarpetRoeSettings;
import net.minecraft.server.level.TicketType;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(TicketType.class)
abstract class TicketTypeMixin {
    @Inject(method = "persist", at = @At("RETURN"), cancellable = true)
    private void roe$persistAmsNoteBlockTickets(CallbackInfoReturnable<Boolean> cir) {
        if (!cir.getReturnValueZ() && CarpetRoeSettings.persistentAmsNoteBlockTickets
                && AmsNoteBlockTickets.isNoteBlockLoader((TicketType) (Object) this)) {
            cir.setReturnValue(true);
        }
    }
}
