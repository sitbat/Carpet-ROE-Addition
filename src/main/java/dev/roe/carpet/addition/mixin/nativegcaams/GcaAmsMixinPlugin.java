package dev.roe.carpet.addition.mixin.nativegcaams;

import dev.roe.carpet.addition.checkpoint.storage.FixedC2meDistribution;
import dev.roe.carpet.addition.checkpoint.storage.GcaAmsDistribution;
import java.util.List;
import java.util.Set;
import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

public final class GcaAmsMixinPlugin implements IMixinConfigPlugin {
    @Override
    public boolean shouldApplyMixin(String targetClassName, String mixinClassName) {
        if (!FixedC2meDistribution.enabled()) {
            return false;
        }
        return targetClassName.startsWith("dev.dubhe.")
                ? GcaAmsDistribution.verifiedGca() : GcaAmsDistribution.verifiedAms();
    }

    @Override public void onLoad(String mixinPackage) {}
    @Override public String getRefMapperConfig() { return null; }
    @Override public void acceptTargets(Set<String> own, Set<String> others) {}
    @Override public List<String> getMixins() { return null; }
    @Override public void preApply(String target, ClassNode node, String mixin, IMixinInfo info) {}
    @Override public void postApply(String target, ClassNode node, String mixin, IMixinInfo info) {}
}
