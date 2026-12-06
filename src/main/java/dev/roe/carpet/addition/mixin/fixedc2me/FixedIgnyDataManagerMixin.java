package dev.roe.carpet.addition.mixin.fixedc2me;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import dev.roe.carpet.addition.checkpoint.storage.FixedIgnyWorldFiles;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;

@Pseudo
@Mixin(targets = "com.liuyue.igny.manager.BaseDataManager", remap = false)
public abstract class FixedIgnyDataManagerMixin {
    @WrapMethod(method = {"load", "save"})
    private void roe$guardNativeOperation(Operation<Void> original) {
        // Loading can migrate a legacy path or resave an upgraded payload.
        try (var ignored = FixedIgnyWorldFiles.beginNativeOperation()) {
            original.call();
        }
    }
}
