package dev.roe.carpet.addition.realplayer;

import carpet.patches.EntityPlayerMPFake;
import com.mojang.brigadier.Command;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.StringArgumentType;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.UuidArgument;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.phys.Vec2;
import net.minecraft.world.phys.Vec3;

public final class RealPlayerCommand {
    private static final Set<String> RESOLVING = new HashSet<>();

    private RealPlayerCommand() {}

    public static void register(CommandDispatcher<CommandSourceStack> dispatcher) {
        Command<CommandSourceStack> closeSession = context -> despawn(
                context.getSource(), StringArgumentType.getString(context, "player"));
        dispatcher.register(Commands.literal("realplayer")
                .requires(RealPlayerSessions::canUse)
                .then(Commands.argument("player", StringArgumentType.word())
                        .then(Commands.literal("spawn").executes(context -> spawn(
                                context.getSource(), StringArgumentType.getString(context, "player"))))
                        .then(Commands.literal("kill").executes(closeSession))
                        .then(Commands.literal("despawn").executes(closeSession))));
        dispatcher.register(Commands.literal("realplayerRecovery")
                .requires(source -> !(source.getEntity() instanceof EntityPlayerMPFake)
                        && Commands.<CommandSourceStack>hasPermission(Commands.LEVEL_OWNERS).test(source))
                .then(Commands.argument("owner", UuidArgument.uuid())
                        .then(Commands.literal("inspect").executes(context -> RealPlayerRecovery.inspect(
                                context.getSource(), UuidArgument.getUuid(context, "owner"))))
                        .then(Commands.literal("apply").then(Commands.argument("revision", UuidArgument.uuid())
                                .executes(context -> RealPlayerRecovery.resolve(context.getSource(),
                                        UuidArgument.getUuid(context, "owner"), UuidArgument.getUuid(context, "revision"), true))))
                        .then(Commands.literal("archive").then(Commands.argument("revision", UuidArgument.uuid())
                                .executes(context -> RealPlayerRecovery.resolve(context.getSource(),
                                        UuidArgument.getUuid(context, "owner"), UuidArgument.getUuid(context, "revision"), false))))));
    }

    private static int spawn(CommandSourceStack source, String name) {
        if (!FabricLoader.getInstance().isModLoaded("gca")) {
            source.sendFailure(Component.literal("Gugle Carpet Addition is required for inventory sessions."));
            return 0;
        }
        MinecraftServer server = source.getServer();
        String key = name.toLowerCase(Locale.ROOT);
        if (!RESOLVING.add(key)) {
            source.sendFailure(Component.literal("A profile lookup is already in progress for that name."));
            return 0;
        }
        Vec3 position = source.getPosition();
        Vec2 rotation = source.getRotation();
        VerifiedPlayerProfiles.find(server, name).whenCompleteAsync((profile, exception) -> {
            RESOLVING.remove(key);
            if (!RealPlayerSessions.canUse(source) || (source.getEntity() instanceof ServerPlayer player
                    && (server.getPlayerList().getPlayer(player.getUUID()) != player
                    || !RealPlayerSessions.canUse(player.createCommandSourceStack())))) {
                return;
            }
            if (exception != null || profile.isEmpty()) {
                source.sendFailure(Component.literal("The official player profile could not be verified."));
                return;
            }
            Component failure = RealPlayerSessions.spawn(source, profile.get(), position, rotation);
            if (failure != null) {
                source.sendFailure(failure);
            } else {
                source.sendSuccess(() -> Component.literal("Opened an inventory session for " + profile.get().name()), true);
            }
        }, server);
        return 1;
    }

    private static int despawn(CommandSourceStack source, String name) {
        ServerPlayer player = RealPlayerSessions.findByName(source.getServer().getPlayerList(), name);
        if (player == null) {
            source.sendFailure(Component.literal("That player does not have an active inventory session."));
            return 0;
        }
        if (!RealPlayerSessions.despawn(player)) {
            source.sendFailure(Component.literal("Could not close the inventory session. Check the server log."));
            return 0;
        }
        source.sendSuccess(() -> Component.literal("Closed the inventory session for " + name), true);
        return 1;
    }
}
