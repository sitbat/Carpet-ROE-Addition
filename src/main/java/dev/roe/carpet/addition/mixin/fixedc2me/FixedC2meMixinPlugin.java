package dev.roe.carpet.addition.mixin.fixedc2me;

import dev.roe.carpet.addition.checkpoint.storage.FixedC2meDistribution;
import dev.roe.carpet.addition.checkpoint.storage.FixedIgnyWorldFiles;
import dev.roe.carpet.addition.checkpoint.storage.inventory.InventoryRosterCompatibility;
import java.util.List;
import java.util.Set;
import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

public final class FixedC2meMixinPlugin implements IMixinConfigPlugin {
    @Override
    public boolean shouldApplyMixin(String targetClassName, String mixinClassName) {
        if (mixinClassName.contains(".FixedScalableLuxCutMixin")) {
            return FixedC2meDistribution.scalableLuxEnabled();
        }
        if (mixinClassName.endsWith(".InventoryRosterMixin")) {
            return FixedC2meDistribution.enabled() && InventoryRosterCompatibility.supported();
        }
        if (mixinClassName.endsWith(".FixedIgnyDataManagerMixin")) {
            return FixedC2meDistribution.nativeBackupRequested() && FixedC2meDistribution.enabled()
                    && FixedIgnyWorldFiles.available();
        }
        return FixedC2meDistribution.enabled();
    }

    @Override public void onLoad(String mixinPackage) {}
    @Override public String getRefMapperConfig() { return null; }
    @Override public void acceptTargets(Set<String> myTargets, Set<String> otherTargets) {}
    @Override public List<String> getMixins() { return null; }
    @Override public void preApply(String name, ClassNode node, String mixin, IMixinInfo info) {}
    @Override public void postApply(String name, ClassNode node, String mixin, IMixinInfo info) {}
}
