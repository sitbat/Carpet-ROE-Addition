package dev.roe.carpet.addition.mixin.fixedorg;

import com.google.gson.JsonObject;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.roe.carpet.addition.checkpoint.storage.OrgWorldRules;
import java.io.File;
import java.util.Map;
import net.minecraft.server.MinecraftServer;
import org.slf4j.Logger;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(targets = "boat.carpetorgaddition.rule.RuleConfig", remap = false)
public abstract class OrgRuleConfigMixin {
    @Shadow(remap = false) @Final private File file;

    @Inject(method = "<init>", at = @At("TAIL"))
    private void roe$bind(MinecraftServer server, CallbackInfo callback) {
        OrgWorldRules.bind(server, file);
    }

    @WrapMethod(method = "read")
    private Map<String, String> roe$proveRead(Operation<Map<String, String>> original) {
        OrgWorldRules.Trial read = OrgWorldRules.begin(file, true);
        boolean completed = false;
        try {
            Map<String, String> result = original.call();
            completed = true;
            return result;
        } finally {
            OrgWorldRules.finish(read, completed);
        }
    }

    @WrapOperation(method = "read",
            at = @At(value = "INVOKE", target = "Ljava/io/File;isFile()Z"))
    private boolean roe$proveMissing(File path, Operation<Boolean> original) {
        boolean isFile = original.call(path);
        if (!isFile) {
            OrgWorldRules.proveAbsence(path);
        }
        return isFile;
    }

    @Inject(method = "load", at = @At("HEAD"))
    private void roe$revalidate(CallbackInfo callback) {
        OrgWorldRules.revalidatingRuleValues();
    }

    @WrapOperation(method = "read",
            at = @At(value = "INVOKE", target = "Lorg/slf4j/Logger;warn(Ljava/lang/String;Ljava/lang/Throwable;)V"))
    private void roe$readFailed(Logger logger, String text, Throwable error, Operation<Void> original) {
        OrgWorldRules.rejectRead();
        original.call(logger, text, error);
    }

    @WrapOperation(method = "load",
            at = @At(value = "INVOKE", target = "Lorg/slf4j/Logger;warn(Ljava/lang/String;Ljava/lang/Object;Ljava/lang/Object;)V"))
    private void roe$invalidRule(Logger logger, String text, Object rule, Object error, Operation<Void> original) {
        OrgWorldRules.invalidRuleValue();
        original.call(logger, text, rule, error);
    }

    @WrapOperation(method = "save(Lcom/google/gson/JsonObject;)V",
            at = @At(value = "INVOKE",
                    target = "Lboat/carpetorgaddition/util/IOUtils;write(Ljava/io/File;Lcom/google/gson/JsonObject;)V"))
    private void roe$publishWrite(File path, JsonObject rules, Operation<Void> original) {
        OrgWorldRules.Trial write = OrgWorldRules.begin(path, false);
        boolean completed = false;
        try {
            original.call(path, rules);
            completed = true;
        } finally {
            OrgWorldRules.finish(write, completed);
        }
    }
}
