package dev.roe.carpet.addition.mixin.storagecarpet;

import carpet.script.ScriptHost;
import carpet.script.value.MapValue;
import carpet.script.value.Value;
import dev.roe.carpet.addition.checkpoint.storage.CarpetWorldFiles;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.ThreadPoolExecutor;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.packs.repository.PackRepository;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

final class ScarpetRuntimeMixin {
    @Mixin(value = ScriptHost.class, remap = false)
    public interface HostAccess extends CarpetWorldFiles.ScriptHostAccess {
        @Override
        @Accessor("moduleData")
        Map<?, ScriptHost.ModuleData> roe$moduleData();
    }

    @Mixin(value = ScriptHost.class, remap = false)
    static abstract class Async {
        @Inject(method = "getExecutor", at = @At("RETURN"))
        private void roe$observeAsyncHost(Value name, CallbackInfoReturnable<ThreadPoolExecutor> callback) {
            if (callback.getReturnValue() != null) {
                CarpetWorldFiles.unverified("Scarpet asynchronous execution has no checkpoint owner");
            }
        }
    }

    @Pseudo
    @Mixin(targets = "carpet.script.utils.AppStoreManager", remap = false)
    static abstract class AppStore {
        @Inject(method = "saveScriptToFile", at = @At("HEAD"))
        private static void roe$observeExternalInstall(CommandSourceStack source, String path, String name,
                String contents, boolean overwrite, CallbackInfoReturnable<Boolean> callback) {
            CarpetWorldFiles.unverified("Scarpet external app installation has no checkpoint owner");
        }

        @Inject(method = "writeUrlToFile", at = @At("HEAD"))
        private static void roe$observeExternalResource(String url, Path target, CallbackInfo callback) {
            CarpetWorldFiles.unverified("Scarpet external resource installation has no checkpoint owner");
        }
    }

    @Pseudo
    @Mixin(targets = "carpet.script.api.Auxiliary", remap = false)
    static abstract class Datapack {
        @Inject(method = "lambda$apply$59", at = @At("HEAD"))
        private static void roe$observeScarpetDatapack(Path target, String name, MapValue content,
                PackRepository packs, MinecraftServer server, Boolean[] result, CallbackInfo callback) {
            CarpetWorldFiles.unverified("Scarpet-created datapacks have no checkpoint owner");
        }
    }
}
