package dev.roe.carpet.addition.mixin;

import dev.roe.carpet.addition.AmsNoteBlockTickets;
import dev.roe.carpet.addition.CarpetRoeSettings;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import java.util.List;
import net.minecraft.server.level.Ticket;
import net.minecraft.world.level.TicketStorage;
import net.minecraft.world.level.saveddata.SavedData;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(TicketStorage.class)
abstract class TicketStorageMixin extends SavedData {
    @Shadow
    @Final
    private Long2ObjectOpenHashMap<List<Ticket>> deactivatedTickets;

    @Inject(method = "activateAllDeactivatedTickets", at = @At("HEAD"))
    private void roe$filterSavedAmsNoteBlockTickets(CallbackInfo ci) {
        if (CarpetRoeSettings.persistentAmsNoteBlockTickets) {
            return;
        }
        // A snapshot can contain ROE-persisted tickets even when this startup has the rule off.
        for (var entries = deactivatedTickets.values().iterator(); entries.hasNext();) {
            List<Ticket> tickets = entries.next();
            if (tickets.removeIf(ticket -> !ticket.getType().persist()
                    && AmsNoteBlockTickets.isNoteBlockLoader(ticket.getType()))) {
                if (tickets.isEmpty()) {
                    entries.remove();
                }
                setDirty();
            }
        }
    }
}
