package dev.roe.carpet.addition.commandgui.inventory;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.logging.LogUtils;
import dev.roe.carpet.addition.command.RoeCommandFeedback;
import java.io.IOException;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.SharedSuggestionProvider;
import net.minecraft.commands.arguments.UuidArgument;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import org.slf4j.Logger;

final class InventoryPolicyCommands {
    private static final Logger LOGGER = LogUtils.getLogger();

    private InventoryPolicyCommands() {}

    static void register(CommandDispatcher<CommandSourceStack> dispatcher,
                         Function<MinecraftServer, InventoryPolicy> policy,
                         Consumer<MinecraftServer> changed, Function<MinecraftServer, Component> status) {
        dispatcher.register(Commands.literal("inventorysync")
                .requires(source -> current(policy, source) != null
                        && (source.getPlayer() == null || InventoryPolicy.isOperator(source.getPlayer())))
                .then(Commands.literal("status").executes(context -> {
                    var source = context.getSource();
                    source.sendSuccess(() -> status.apply(source.getServer()), false);
                    return 1;
                }))
                .then(Commands.literal("reload").executes(context -> {
                    var source = context.getSource();
                    var active = current(policy, source);
                    if (active == null) {
                        return unavailable(source);
                    }
                    boolean loaded = active.reload();
                    notifyChange(changed, source);
                    if (!loaded) {
                        return fail(source, "Inventory policies did not fully load. Check the server log.",
                                "库存同步配置未全部加载，请检查服务端日志。");
                    }
                    RoeCommandFeedback.success(source, "Inventory sync configuration reloaded",
                            Component.literal("已重载库存同步配置"), false);
                    return 1;
                }))
                .then(Commands.literal("trust")
                        .then(Commands.argument("uuid", UuidArgument.uuid())
                                .then(Commands.argument("name", StringArgumentType.word())
                                        .executes(context -> {
                                            var id = UuidArgument.getUuid(context, "uuid");
                                            String name = StringArgumentType.getString(context, "name");
                                            return mutate(policy, changed, context.getSource(), active -> active.trust(id, name),
                                                    "Trusted fake-player account " + name + " / " + id,
                                                    "已信任假人 " + name + " / " + id);
                                        }))))
                .then(Commands.literal("untrust")
                        .then(Commands.argument("uuid", UuidArgument.uuid()).executes(context -> {
                            var id = UuidArgument.getUuid(context, "uuid");
                            return mutate(policy, changed, context.getSource(), active -> active.untrust(id),
                                    "Removed fake-player account " + id, "已移除假人账户 " + id);
                        })))
                .then(blacklist(policy, changed)));
    }

    private static LiteralArgumentBuilder<CommandSourceStack> blacklist(
            Function<MinecraftServer, InventoryPolicy> policy, Consumer<MinecraftServer> changed) {
        return Commands.literal("blacklist").requires(Commands.hasPermission(Commands.LEVEL_ADMINS))
                .then(Commands.literal("add").then(Commands.argument("gameId", StringArgumentType.word())
                        .executes(context -> editBlacklist(policy, changed, context.getSource(),
                                StringArgumentType.getString(context, "gameId"), true))))
                .then(Commands.literal("remove").then(Commands.argument("gameId", StringArgumentType.word())
                        .suggests((context, builder) -> {
                            InventoryPolicy active = current(policy, context.getSource());
                            return SharedSuggestionProvider.suggest(active == null ? Set.of() : active.blacklistedNames(), builder);
                        })
                        .executes(context -> editBlacklist(policy, changed, context.getSource(),
                                StringArgumentType.getString(context, "gameId"), false))))
                .then(Commands.literal("list").executes(context -> {
                    var source = context.getSource();
                    InventoryPolicy active = current(policy, source);
                    if (active == null || !active.blacklistReady()) {
                        return fail(source, "Supply blacklist is unavailable", "取货黑名单尚未就绪");
                    }
                    Set<String> names = active.blacklistedNames();
                    String summary = String.join(", ", names.stream().sorted().toList());
                    RoeCommandFeedback.success(source,
                            names.isEmpty() ? "Supply blacklist is empty" : "Case-sensitive supply blacklist: " + summary,
                            Component.literal(names.isEmpty() ? "取货黑名单为空" : "取货黑名单（区分大小写） " + summary), false);
                    return names.size();
                }));
    }

    private static int editBlacklist(Function<MinecraftServer, InventoryPolicy> policy, Consumer<MinecraftServer> changed,
                                     CommandSourceStack source, String name, boolean added) {
        InventoryPolicy active = current(policy, source);
        if (active == null) {
            return unavailable(source);
        }
        try {
            if (!active.changeBlacklist(name, added)) {
                RoeCommandFeedback.success(source,
                        added ? name + " is already blacklisted" : name + " is absent from the blacklist",
                        Component.literal(added ? name + " 已在取货黑名单中" : "名单中没有此大小写的游戏 ID " + name), false);
                return 0;
            }
        } catch (IOException | RuntimeException error) {
            return fail(source, "Cannot update supply blacklist: " + error.getMessage(),
                    "未能更新取货黑名单。" + error.getMessage());
        }
        notifyChange(changed, source);
        RoeCommandFeedback.success(source, (added ? "Blacklisted " : "Removed from blacklist ") + name,
                Component.literal((added ? "已禁止取货 " : "已解除取货限制 ") + name), true);
        return 1;
    }

    private static int mutate(Function<MinecraftServer, InventoryPolicy> policy, Consumer<MinecraftServer> changed,
                              CommandSourceStack source, Mutation operation, String english, String chinese) {
        InventoryPolicy active = current(policy, source);
        if (active == null) {
            return unavailable(source);
        }
        try {
            operation.apply(active);
        } catch (IOException | RuntimeException error) {
            notifyChange(changed, source);
            return fail(source, "Cannot update inventory roster: " + error.getMessage(),
                    "未能更新库存名册。" + error.getMessage());
        }
        notifyChange(changed, source);
        RoeCommandFeedback.success(source, english, Component.literal(chinese), true);
        return 1;
    }

    private static InventoryPolicy current(Function<MinecraftServer, InventoryPolicy> lookup, CommandSourceStack source) {
        InventoryPolicy result = lookup.apply(source.getServer());
        return result != null && result.isActive() ? result : null;
    }

    private static int unavailable(CommandSourceStack source) {
        return fail(source, "Inventory sync is unavailable", "库存同步尚未就绪");
    }

    private static int fail(CommandSourceStack source, String english, String chinese) {
        source.sendFailure(Component.literal(RoeCommandFeedback.isPlayer(source) ? chinese : english));
        return 0;
    }

    private static void notifyChange(Consumer<MinecraftServer> changed, CommandSourceStack source) {
        try {
            changed.accept(source.getServer());
        } catch (RuntimeException error) {
            LOGGER.warn("Could not notify Command-GUI clients after an inventory policy change", error);
        }
    }

    @FunctionalInterface
    private interface Mutation {
        void apply(InventoryPolicy policy) throws IOException;
    }
}
