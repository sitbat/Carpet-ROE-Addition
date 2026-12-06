package dev.roe.carpet.addition.mixin.storagecarpet;

import dev.roe.carpet.addition.checkpoint.storage.CarpetWorldFiles;
import dev.roe.carpet.addition.checkpoint.storage.FixedC2meBaseline;
import java.util.List;
import java.util.Set;
import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

public final class CarpetWorldFilesMixinPlugin implements IMixinConfigPlugin {
    @Override
    public boolean shouldApplyMixin(String targetClassName, String mixinClassName) {
        if (!CarpetWorldFiles.supportedJar()) {
            return false;
        }
        String name = mixinClassName.substring(mixinClassName.lastIndexOf('.') + 1);
        return name.equals("ScarpetRuntimeMixin$HostAccess") || name.startsWith("ScarpetRuntimeMixin$Fzsd")
                || FixedC2meBaseline.enabled();
    }

    @Override public void onLoad(String mixinPackage) {}
    @Override public String getRefMapperConfig() { return null; }
    @Override public void acceptTargets(Set<String> targets, Set<String> otherTargets) {}
    @Override public List<String> getMixins() { return null; }
    @Override public void preApply(String targetName, ClassNode target, String mixinName, IMixinInfo mixin) {}
    @Override public void postApply(String targetName, ClassNode target, String mixinName, IMixinInfo mixin) {}
}
