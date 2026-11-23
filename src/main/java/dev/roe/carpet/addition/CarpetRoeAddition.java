package dev.roe.carpet.addition;

import carpet.CarpetExtension;
import carpet.CarpetServer;
import java.util.Map;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.server.MinecraftServer;

public final class CarpetRoeAddition implements ModInitializer, CarpetExtension {
    public static final String ID = "carpet-roe-addition";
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
        return Map.of(
                "carpet.rule.fastBlockEntityTickerRemoval.name", "方块实体更新项移除优化",
                "carpet.rule.fastBlockEntityTickerRemoval.desc", "减少清理失效方块实体更新项时的数组搬运。开关在下一次世界更新前生效。");
    }

    public static boolean fastRemovalEnabled() {
        return fastRemoval;
    }
}
