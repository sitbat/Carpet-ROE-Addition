package dev.roe.carpet.addition.realplayer;

import carpet.patches.EntityPlayerMPFake;
import com.mojang.brigadier.Command;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.StringArgumentType;
import dev.roe.carpet.addition.command.RoeCommandFeedback;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.ChatFormatting;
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
            failure(source, "Gugle Carpet Addition is required for inventory sessions.",
                    "无法开启物品栏会话。请先安装 Gugle Carpet Addition（GCA）。");
            return 0;
        }
        MinecraftServer server = source.getServer();
        String key = name.toLowerCase(Locale.ROOT);
        if (!RESOLVING.add(key)) {
            failure(source, "A profile lookup is already in progress for that name.",
                    "正在核验 " + name + " 的正版账号，请等待结果。");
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
                failure(source, "The official player profile could not be verified.",
                        "无法确认 " + name + " 的正版账号。请核对玩家名，或稍后重试。");
                return;
            }
            var verified = profile.get();
            var failure = RealPlayerSessions.spawn(source, verified, position, rotation);
            if (failure != null) {
                reportSpawnFailure(source, verified.name(), verified.id(), failure);
            } else {
                RoeCommandFeedback.success(source, "Opened an inventory session for " + verified.name(),
                        Component.literal("已开启 " + verified.name() + " 的物品栏会话").withStyle(ChatFormatting.GREEN), true);
            }
        }, server);
        return 1;
    }

    private static int despawn(CommandSourceStack source, String name) {
        ServerPlayer player = RealPlayerSessions.findByName(source.getServer().getPlayerList(), name);
        if (player == null) {
            failure(source, "That player does not have an active inventory session.",
                    name + " 没有正在运行的物品栏会话。");
            return 0;
        }
        var closed = RealPlayerSessions.despawn(player);
        if (closed != RealPlayerSessions.CloseResult.CLOSED) {
            reportCloseFailure(source, name, player.getUUID(), closed);
            return 0;
        }
        RoeCommandFeedback.success(source, "Closed the inventory session for " + name,
                Component.literal("已保存并关闭 " + name + " 的物品栏会话").withStyle(ChatFormatting.GREEN), true);
        return 1;
    }

    private static void reportSpawnFailure(CommandSourceStack source, String name, UUID owner,
                                           RealPlayerSessions.SpawnFailure failure) {
        String playerFile = RealPlayerRecovery.playerFile(source.getServer(), owner).toString();
        String message = switch (failure) {
            case ACTIVE -> name + " 已在线、正在登录，或已有物品栏会话。";
            case PENDING -> name + " 有待合并物品。请让管理员运行 /realplayerRecovery " + owner + " inspect。";
            case MISSING_DATA -> name + " 的正版账号已确认，但本服找不到对应存档。\n" + playerFile;
            case UNREADABLE_DATA -> "无法读取 " + name + " 的玩家存档，请查看服务端日志。\n" + playerFile;
            case UUID_MISMATCH -> name + " 的存档 UUID 与正版账号不一致，已拒绝开启会话。\n" + playerFile;
            case INVALID_ITEMS -> name + " 的存档含有无法读取的物品，请查看服务端日志。\n" + playerFile;
            case ITEM_PREPARATION_FAILED -> "无法载入 " + name + " 的物品栏，请查看服务端日志。";
            case PLACEMENT_FAILED -> "无法生成 " + name + " 的会话假人，请查看服务端日志。";
        };
        failure(source, failure.english, message);
    }

    private static void reportCloseFailure(CommandSourceStack source, String name, UUID owner,
                                           RealPlayerSessions.CloseResult result) {
        String message = switch (result) {
            case CONFLICT_PROTECTED -> "原存档有冲突或无法读取，改动已保存为待合并物品。";
            case CONFLICT_UNCHANGED -> "原存档有冲突或无法读取。请检查原存档后重试。";
            case WRITE_PROTECTED -> "写入原存档失败，改动已保存为待合并物品。";
            case ARCHIVE_FAILED -> "物品已写入，但待合并记录归档失败。请检查归档目录后重试。";
            case SAVE_FAILED -> "保存物品失败。请检查服务端日志和存档目录的写入权限。";
            case REMOVAL_FAILED, NO_SESSION -> "无法结束会话，请查看服务端日志。";
            case CLOSED -> throw new IllegalArgumentException("Session closed successfully");
        };
        String path = switch (result) {
            case CONFLICT_UNCHANGED -> "\n" + RealPlayerRecovery.playerFile(source.getServer(), owner);
            case CONFLICT_PROTECTED, WRITE_PROTECTED, ARCHIVE_FAILED, SAVE_FAILED ->
                    "\n" + RealPlayerRecovery.pendingFile(source.getServer(), owner);
            default -> "";
        };
        failure(source, "Could not close the inventory session. Check the server log.",
                "未能关闭 " + name + " 的物品栏会话。" + message + path);
    }

    static void failure(CommandSourceStack source, String english, String chinese) {
        source.sendFailure(Component.literal(RoeCommandFeedback.isPlayer(source) ? chinese : english));
    }
}
