package dev.roe.carpet.addition;

import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.TicketType;

public final class AmsNoteBlockTickets {
    private static final Identifier TYPE_ID = Identifier.fromNamespaceAndPath("carpetamsaddition", "note_block_loader");

    private AmsNoteBlockTickets() {}

    public static boolean isNoteBlockLoader(TicketType type) {
        return type == BuiltInRegistries.TICKET_TYPE.getValue(TYPE_ID);
    }
}
