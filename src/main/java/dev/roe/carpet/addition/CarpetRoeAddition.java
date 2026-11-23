package dev.roe.carpet.addition;

import carpet.CarpetExtension;
import carpet.CarpetServer;
import java.util.Map;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.server.MinecraftServer;

public final class CarpetRoeAddition implements ModInitializer, CarpetExtension {
    public static final String ID = "carpet-roe-addition";
    private static final String RULE_DESCRIPTION_KEY = "carpet.rule.fastBlockEntityTickerRemoval.desc";
    private static final String RULE_DESCRIPTION = "Reduces reference moves when removing inactive block entity tickers. Applies before the next world tick.";
    private static boolean fastRemoval;

    @Override
    public void onInitialize() {
        CarpetServer.manageExtension(this);
    }

    @Override
    public String version() {
        return FabricLoader.getInstance().getModContainer(ID).orElseThrow().getMetadata().getVersion().getFriendlyString();
    }

    @Override
    public void onGameStarted() {
        CarpetServer.settingsManager.parseSettingsClass(CarpetRoeSettings.class);
    }

    @Override
    public void onServerLoaded(MinecraftServer server) {
        fastRemoval = CarpetRoeSettings.fastBlockEntityTickerRemoval;
    }

    @Override
    public void onTick(MinecraftServer server) {
        fastRemoval = CarpetRoeSettings.fastBlockEntityTickerRemoval;
    }

    @Override
    public void onServerClosed(MinecraftServer server) {
        fastRemoval = false;
    }

    @Override
    public Map<String, String> canHasTranslations(String language) {
        return switch (language) {
            case "en_us" -> Map.of(RULE_DESCRIPTION_KEY, RULE_DESCRIPTION);
            case "zh_cn" -> Map.of(RULE_DESCRIPTION_KEY, "减少移除失效方块实体 ticker 时的数组搬运量。设定在下一次世界更新前生效。");
            default -> Map.of();
        };
    }

    public static boolean fastRemovalEnabled() {
        return fastRemoval;
    }
}
