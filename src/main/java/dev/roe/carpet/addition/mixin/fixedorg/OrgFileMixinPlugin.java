package dev.roe.carpet.addition.mixin.fixedorg;

import dev.roe.carpet.addition.checkpoint.storage.FixedC2meDistribution;
import dev.roe.carpet.addition.checkpoint.storage.OrgRulesCompatibility;
import java.io.IOException;
import java.util.List;
import java.util.Set;
import net.fabricmc.loader.api.FabricLoader;
import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

public final class OrgFileMixinPlugin implements IMixinConfigPlugin {
    private boolean enabled;

    @Override
    public void onLoad(String mixinPackage) {
        if (FixedC2meDistribution.enabled() && FabricLoader.getInstance().isModLoaded("carpet-org-addition")) {
            try {
                OrgRulesCompatibility.requireSupported();
                enabled = true;
            } catch (IOException unsupported) {
                // Only the online capture is unavailable on a different ORG release.
            }
        }
    }

    @Override public boolean shouldApplyMixin(String target, String mixin) { return enabled; }
    @Override public String getRefMapperConfig() { return null; }
    @Override public void acceptTargets(Set<String> own, Set<String> others) {}
    @Override public List<String> getMixins() { return null; }
    @Override public void preApply(String name, ClassNode node, String mixin, IMixinInfo info) {}
    @Override public void postApply(String name, ClassNode node, String mixin, IMixinInfo info) {}
}
