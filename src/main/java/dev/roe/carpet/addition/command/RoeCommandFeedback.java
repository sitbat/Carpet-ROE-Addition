package dev.roe.carpet.addition.command;

import dev.roe.carpet.addition.mixin.RoeCommandSourceAccess;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.network.chat.Component;

public final class RoeCommandFeedback {
    private RoeCommandFeedback() {
    }

    public static boolean isPlayer(CommandSourceStack source) {
        // /execute as changes the command entity but keeps the original feedback recipient.
        CommandSource recipient = ((RoeCommandSourceAccess) source).roe$feedbackSource();
        var players = source.getServer().getPlayerList();
        return players != null && players.getPlayers().stream().anyMatch(player -> player.commandSource() == recipient);
    }

    public static void success(CommandSourceStack source, String english, Component chinese, boolean broadcast) {
        if (!isPlayer(source)) {
            source.sendSuccess(() -> Component.literal(english), broadcast);
            return;
        }
        source.sendSuccess(() -> chinese, false);
        // Keep the original vanilla operator message and the log receipt used by server tooling.
        var access = (RoeCommandSourceAccess) source;
        if (broadcast && !source.isSilent() && access.roe$feedbackSource().shouldInformAdmins()) {
            access.roe$broadcastToAdmins(Component.literal(english));
        }
    }
}
