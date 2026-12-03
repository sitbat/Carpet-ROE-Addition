package dev.roe.carpet.addition.mixin.nativegcaams;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.roe.carpet.addition.checkpoint.storage.GcaAmsOwners;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Pseudo
@Mixin(targets = {"carpetamsaddition.config.template.AbstractListJsonConfig",
        "carpetamsaddition.config.template.AbstractMapJsonConfig"}, remap = false)
abstract class AmsTemplateOwnerMixin {
    @Shadow(remap = false) @Final protected Path configPath;
    @Unique private GcaAmsOwners.NativeOperation roe$operation;
    @Unique private byte[] roe$bytes;

    @Inject(method = {"loadFromJson", "saveToJson"}, at = @At("HEAD"))
    private void roe$begin(CallbackInfo callback) {
        if (roe$operation != null) {
            roe$operation.fail();
        }
        roe$operation = GcaAmsOwners.beginAmsTemplate(configPath);
        roe$bytes = null;
    }

    @WrapOperation(method = "loadFromJson", at = @At(value = "INVOKE",
            target = "Ljava/nio/file/Files;notExists(Ljava/nio/file/Path;[Ljava/nio/file/LinkOption;)Z"))
    private boolean roe$observeMissing(Path file, LinkOption[] options, Operation<Boolean> original) {
        boolean missing = original.call(file, options);
        if (missing && roe$operation != null) {
            if (Files.notExists(file, LinkOption.NOFOLLOW_LINKS)) {
                roe$operation.completeAms(null);
            } else {
                roe$operation.fail();
            }
            roe$operation = null;
        }
        return missing;
    }

    @WrapOperation(method = "loadFromJson", at = @At(value = "INVOKE",
            target = "Ljava/nio/file/Files;readAllBytes(Ljava/nio/file/Path;)[B"))
    private byte[] roe$read(Path file, Operation<byte[]> original) {
        var bytes = original.call(file);
        if (roe$operation != null && Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            roe$bytes = bytes;
        }
        return bytes;
    }

    @WrapOperation(method = "loadFromJson", require = 0, at = @At(value = "INVOKE",
            target = "Ljava/util/List;addAll(Ljava/util/Collection;)Z"))
    private boolean roe$listAccepted(List<?> destination, Collection<?> decoded, Operation<Boolean> original) {
        boolean result = original.call(destination, decoded);
        roe$accepted();
        return result;
    }

    @WrapOperation(method = "loadFromJson", require = 0, at = @At(value = "INVOKE",
            target = "Ljava/util/Map;putAll(Ljava/util/Map;)V"))
    private void roe$mapAccepted(Map<?, ?> destination, Map<?, ?> decoded, Operation<Void> original) {
        original.call(destination, decoded);
        roe$accepted();
    }

    @WrapOperation(method = "saveToJson", at = @At(value = "INVOKE",
            target = "Ljava/nio/file/Files;write(Ljava/nio/file/Path;[B[Ljava/nio/file/OpenOption;)Ljava/nio/file/Path;"))
    private Path roe$write(Path file, byte[] bytes, OpenOption[] options, Operation<Path> original) throws IOException {
        var output = original.call(file, bytes, options);
        if (roe$operation != null && Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            roe$bytes = bytes;
            roe$accepted();
        }
        return output;
    }

    @Inject(method = {"loadFromJson", "saveToJson"}, at = @At("RETURN"))
    private void roe$complete(CallbackInfo callback) {
        if (roe$operation != null) {
            roe$operation.fail();
            roe$operation = null;
        }
        roe$bytes = null;
    }

    @Unique
    private void roe$accepted() {
        if (roe$operation != null && roe$bytes != null) {
            roe$operation.completeAms(roe$bytes);
            roe$operation = null;
        }
    }
}
