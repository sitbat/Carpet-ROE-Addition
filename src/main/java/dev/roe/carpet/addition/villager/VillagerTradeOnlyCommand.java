package dev.roe.carpet.addition.villager;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.brigadier.exceptions.SimpleCommandExceptionType;
import dev.roe.carpet.addition.CarpetRoeSettings;
import dev.roe.carpet.addition.command.RoeCommandFeedback;
import java.util.List;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import net.minecraft.commands.CommandBuildContext;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.SharedSuggestionProvider;
import net.minecraft.commands.arguments.IdentifierArgument;
import net.minecraft.commands.arguments.ResourceArgument;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;

public final class VillagerTradeOnlyCommand {
    private static final SimpleCommandExceptionType UNAVAILABLE = new SimpleCommandExceptionType(
            Component.literal("Villager trade-only blocks have not finished loading."));

    private VillagerTradeOnlyCommand() {}

    public static void register(CommandDispatcher<CommandSourceStack> dispatcher, CommandBuildContext buildContext) {
        Predicate<CommandSourceStack> enabled = source -> CarpetRoeSettings.villagerTradeOnly;
        dispatcher.register(Commands.literal("villagerTradeOnly")
                .requires(enabled.and(Commands.hasPermission(Commands.LEVEL_GAMEMASTERS)))
                .then(Commands.literal("add")
                        .then(Commands.argument("block", ResourceArgument.resource(buildContext, Registries.BLOCK))
                                .executes(context -> add(context.getSource(), BuiltInRegistries.BLOCK.getKey(
                                        ResourceArgument.getResource(context, "block", Registries.BLOCK).value())))))
                .then(Commands.literal("remove")
                        .then(Commands.argument("block", IdentifierArgument.id())
                                .suggests((context, builder) -> SharedSuggestionProvider.suggestResource(
                                        configuredBlocks(context.getSource()), builder))
                                .executes(context -> remove(context.getSource(),
                                        IdentifierArgument.getId(context, "block")))))
                .then(Commands.literal("list").executes(context -> list(context.getSource()))));
    }

    private static VillagerTradeOnly requireConfiguration(CommandSourceStack source) throws CommandSyntaxException {
        var data = VillagerTradeOnly.forServer(source.getServer());
        if (data == null) {
            throw UNAVAILABLE.create();
        }
        return data;
    }

    private static List<Identifier> configuredBlocks(CommandSourceStack source) {
        var data = VillagerTradeOnly.forServer(source.getServer());
        return data == null ? List.of() : data.configuredBlocks();
    }

    private static int add(CommandSourceStack source, Identifier block) throws CommandSyntaxException {
        if (!requireConfiguration(source).addBlock(source.getServer(), block)) {
            return failure(source, block + " is already configured.", block + " 已登记为交易模式触发方块。");
        }
        RoeCommandFeedback.success(source, "Added villager trade-only block " + block,
                Component.literal("已添加交易模式触发方块 " + block), true);
        return 1;
    }

    private static int remove(CommandSourceStack source, Identifier block) throws CommandSyntaxException {
        if (!requireConfiguration(source).removeBlock(source.getServer(), block)) {
            return failure(source, block + " is not configured.", block + " 尚未登记为交易模式触发方块。");
        }
        RoeCommandFeedback.success(source, "Removed villager trade-only block " + block,
                Component.literal("已移除交易模式触发方块 " + block), true);
        return 1;
    }

    private static int list(CommandSourceStack source) throws CommandSyntaxException {
        var blocks = requireConfiguration(source).configuredBlocks();
        if (blocks.isEmpty()) {
            RoeCommandFeedback.success(source, "No villager trade-only blocks are configured.",
                    Component.literal("尚未登记村民交易模式触发方块。"), false);
        } else {
            String ids = blocks.stream().map(Identifier::toString).collect(Collectors.joining(", "));
            RoeCommandFeedback.success(source, "Villager trade-only blocks (" + blocks.size() + "): " + ids,
                    Component.literal("村民交易模式触发方块（" + blocks.size() + "） " + ids), false);
        }
        return blocks.size();
    }

    private static int failure(CommandSourceStack source, String english, String chinese) {
        source.sendFailure(Component.literal(RoeCommandFeedback.isPlayer(source) ? chinese : english));
        return 0;
    }
}
