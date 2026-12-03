package dev.roe.carpet.addition.checkpoint.storage.xaero.mixin;

import dev.roe.carpet.addition.checkpoint.storage.xaero.XaeroMapProperties;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;

@Pseudo
@Mixin(targets = "xaero.map.server.level.LevelMapProperties", remap = false)
public abstract class XaeroLevelMapIdentityMixin implements XaeroMapProperties.NativeProperties {
    @Override
    @Shadow
    public abstract int getId();
}
