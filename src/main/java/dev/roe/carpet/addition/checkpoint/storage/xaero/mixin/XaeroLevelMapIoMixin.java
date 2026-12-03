package dev.roe.carpet.addition.checkpoint.storage.xaero.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import dev.roe.carpet.addition.checkpoint.storage.xaero.XaeroMapProperties;
import java.nio.file.Path;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.Coerce;

@Pseudo
@Mixin(targets = "xaero.map.server.level.LevelMapPropertiesIO", remap = false)
public abstract class XaeroLevelMapIoMixin {
    @WrapMethod(method = "load(Ljava/nio/file/Path;Lxaero/map/server/level/LevelMapProperties;)V")
    private void roe$load(Path path, @Coerce Object properties, Operation<Void> original) {
        try (var mutation = XaeroMapProperties.begin(path)) {
            try {
                original.call(path, properties);
            } catch (Throwable failure) {
                mutation.loadFailed(failure);
                throw failure;
            }
            mutation.loaded(((XaeroMapProperties.NativeProperties) properties).getId());
        }
    }

    @WrapMethod(method = "save(Ljava/nio/file/Path;Lxaero/map/server/level/LevelMapProperties;)V")
    private void roe$save(Path path, @Coerce Object properties, Operation<Void> original) {
        try (var mutation = XaeroMapProperties.begin(path)) {
            original.call(path, properties);
            mutation.saved(((XaeroMapProperties.NativeProperties) properties).getId());
        }
    }
}
