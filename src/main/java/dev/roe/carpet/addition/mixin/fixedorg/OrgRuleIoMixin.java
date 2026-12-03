package dev.roe.carpet.addition.mixin.fixedorg;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.roe.carpet.addition.checkpoint.storage.OrgWorldRules;
import java.io.BufferedReader;
import java.io.File;
import java.nio.charset.Charset;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(targets = "boat.carpetorgaddition.util.IOUtils", remap = false)
public abstract class OrgRuleIoMixin {
    @WrapOperation(method = "readJson(Ljava/io/File;Ljava/lang/Class;)Ljava/lang/Object;",
            at = @At(value = "INVOKE",
                    target = "Lboat/carpetorgaddition/util/IOUtils;toReader(Ljava/io/File;)Ljava/io/BufferedReader;"))
    private static BufferedReader roe$readRuleBytes(File path, Operation<BufferedReader> original) {
        BufferedReader observed = OrgWorldRules.nativeRuleReader(path);
        return observed == null ? original.call(path) : observed;
    }

    @Inject(method = "write(Ljava/io/File;Ljava/lang/String;Ljava/nio/charset/Charset;)V", at = @At("HEAD"))
    private static void roe$writeRuleBytes(File path, String text, Charset charset, CallbackInfo callback) {
        OrgWorldRules.beforeNativeWrite(path, text, charset);
    }
}
