package dev.roe.carpet.addition;

import carpet.CarpetExtension;
import carpet.CarpetServer;
import com.mojang.brigadier.CommandDispatcher;
import dev.roe.carpet.addition.checkpoint.CheckpointRestart;
import dev.roe.carpet.addition.commandgui.CommandGuiFeatures;
import dev.roe.carpet.addition.realplayer.RealPlayerCommand;
import dev.roe.carpet.addition.realplayer.RealPlayerSessions;
import dev.roe.carpet.addition.report.MacSystemReportHardware;
import dev.roe.carpet.addition.villager.VillagerTradeOnly;
import dev.roe.carpet.addition.villager.VillagerTradeOnlyCommand;
import java.util.Map;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.commands.CommandBuildContext;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.TicketStorage;

public final class CarpetRoeAddition implements ModInitializer, CarpetExtension {
    public static final String ID = "carpet-roe-addition";
    private static boolean fastRemoval;

    @Override
    public void onInitialize() {
        CarpetServer.manageExtension(this);
        CommandGuiFeatures.initialize();
    }

    @Override
    public String version() {
        return FabricLoader.getInstance().getModContainer(ID).orElseThrow().getMetadata().getVersion().getFriendlyString();
    }

    @Override
    public void onGameStarted() {
        CarpetServer.settingsManager.parseSettingsClass(CarpetRoeSettings.class);
        CarpetServer.settingsManager.registerRuleObserver((source, rule, input) -> {
            if (source == null) {
                return;
            }
            if (rule.name().equals("commandGuiInventorySync") || rule.name().equals("commandGuiRuleCatalog")) {
                CommandGuiFeatures.rulesChanged(source.getServer());
            }
            if (rule.name().equals("asyncMacSystemReportHardware")) {
                MacSystemReportHardware.update(source.getServer(), CarpetRoeSettings.asyncMacSystemReportHardware);
            }
            if (!rule.name().equals("persistentAmsNoteBlockTickets")) {
                return;
            }
            // A save-all flush immediately after a toggle must encode the new policy.
            for (ServerLevel level : source.getServer().getAllLevels()) {
                TicketStorage storage = level.getChunkSource().getDataStorage().get(TicketStorage.TYPE);
                if (storage != null) {
                    storage.setDirty();
                }
            }
        });
    }

    @Override
    public void onServerLoaded(MinecraftServer server) {
        fastRemoval = CarpetRoeSettings.fastBlockEntityTickerRemoval;
        MacSystemReportHardware.update(server, CarpetRoeSettings.asyncMacSystemReportHardware);
    }

    @Override
    public void onServerLoadedWorlds(MinecraftServer server) {
        VillagerTradeOnly.load(server);
        CommandGuiFeatures.start(server);
    }

    @Override
    public void onTick(MinecraftServer server) {
        fastRemoval = CarpetRoeSettings.fastBlockEntityTickerRemoval;
        RealPlayerSessions.discardClosedViewers();
        CommandGuiFeatures.tick(server);
    }

    @Override
    public void registerCommands(CommandDispatcher<CommandSourceStack> dispatcher, CommandBuildContext context) {
        RealPlayerCommand.register(dispatcher);
        CheckpointRestart.register(dispatcher);
        VillagerTradeOnlyCommand.register(dispatcher, context);
        CommandGuiFeatures.registerCommands(dispatcher);
    }

    @Override
    public void onPlayerLoggedIn(ServerPlayer player) {
        CommandGuiFeatures.playerJoined(player);
    }

    @Override
    public void onServerClosed(MinecraftServer server) {
        MacSystemReportHardware.update(server, false);
        CommandGuiFeatures.stop(server);
        VillagerTradeOnly.unload(server);
        fastRemoval = false;
    }

    @Override
    public Map<String, String> canHasTranslations(String language) {
        return Map.ofEntries(
                Map.entry("carpet.rule.fastBlockEntityTickerRemoval.name", "方块实体更新项移除优化"),
                Map.entry("carpet.rule.fastBlockEntityTickerRemoval.desc", "减少清理失效方块实体更新项时的数组搬运。开关在下一次世界更新前生效。"),
                Map.entry("carpet.rule.persistentAmsNoteBlockTickets.name", "保存 AMS 音符盒加载票"),
                Map.entry("carpet.rule.persistentAmsNoteBlockTickets.desc", "随世界保存仍有效的 AMS 音符盒加载票，在重启或回档时恢复剩余时长。"),
                Map.entry("carpet.rule.excludeFakePlayersFromPlayerLimit.name", "假人不占玩家名额"),
                Map.entry("carpet.rule.excludeFakePlayersFromPlayerLimit.desc", "检查服务端登录人数上限时只计入真人玩家。开关对后续登录检查立即生效。"),
                Map.entry("carpet.rule.commandRealPlayer.name", "离线玩家背包会话"),
                Map.entry("carpet.rule.commandRealPlayer.desc", "设置 /realplayer 召唤和访问离线玩家物品栏所需的权限。"),
                Map.entry("carpet.rule.checkpointRestart.name", "检查点重启"),
                Map.entry("carpet.rule.checkpointRestart.desc", "在游戏刻结束时保存支持的运行状态，等区块和常驻假人就绪后恢复。"),
                Map.entry("carpet.rule.checkpointBackup.name", "检查点备份"),
                Map.entry("carpet.rule.checkpointBackup.desc", "允许配套 Prime Backup 创建检查点备份。需要同时开启检查点重启。"),
                Map.entry("carpet.rule.checkpointReplaceStop.name", "原版停服走检查点"),
                Map.entry("carpet.rule.checkpointReplaceStop.desc", "普通停服命令等待检查点写入。需要同时开启检查点重启。恢复期间停服会保留原检查点。"),
                Map.entry("carpet.rule.peekCompatibility.name", "Peek 容器提示兼容"),
                Map.entry("carpet.rule.peekCompatibility.desc", "向跟踪区块的客户端同步潜影盒和饰纹陶罐内容，供 Peek 显示。服务端已安装 Peek 时由 Peek 处理。"),
                Map.entry("carpet.rule.asyncMacSystemReportHardware.name", "macOS 报告硬件预热"),
                Map.entry("carpet.rule.asyncMacSystemReportHardware.desc", "后台采集显卡和物理内存信息。快照就绪后，报告复用采集结果。"),
                Map.entry("carpet.rule.villagerTradeOnly.name", "村民交易模式"),
                Map.entry("carpet.rule.villagerTradeOnly.desc", "开放 /villagerTradeOnly。登记方块上的村民暂停完整 AI，保留交易与补货。"),
                Map.entry("carpet.rule.commandGuiInventorySync.name", "Command-GUI 假人库存与取货"),
                Map.entry("carpet.rule.commandGuiInventorySync.desc", "向 Command-GUI 客户端同步已确认假人的库存，开放取货服务和 /inventorysync。"),
                Map.entry("carpet.rule.commandGuiRuleCatalog.name", "Command-GUI Carpet 规则目录"),
                Map.entry("carpet.rule.commandGuiRuleCatalog.desc", "向有权限的 Command-GUI 客户端提供 Carpet 规则、当前值和开服默认值。"));
    }

    public static boolean fastRemovalEnabled() {
        return fastRemoval;
    }
}
