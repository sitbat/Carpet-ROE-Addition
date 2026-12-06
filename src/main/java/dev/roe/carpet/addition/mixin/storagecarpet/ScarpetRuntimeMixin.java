package dev.roe.carpet.addition.mixin.storagecarpet;

import carpet.script.CarpetContext;
import carpet.script.CarpetEventServer;
import carpet.script.CarpetScriptHost;
import carpet.script.CarpetScriptServer;
import carpet.script.Module;
import carpet.script.ScriptHost;
import carpet.script.value.FunctionValue;
import carpet.script.value.MapValue;
import carpet.script.value.NumericValue;
import carpet.script.value.Value;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.roe.carpet.addition.checkpoint.CheckpointRestart;
import dev.roe.carpet.addition.checkpoint.storage.CarpetWorldFiles;
import dev.roe.carpet.addition.checkpoint.storage.FixedFzsdScore;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadPoolExecutor;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.packs.repository.PackRepository;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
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

    @Mixin(value = CarpetScriptHost.class, remap = false)
    static abstract class FzsdHost implements FixedFzsdScore.HostState {
        @Shadow private Tag globalState;
        @Shadow private int saveTimeout;
        @Unique private Map<String, FunctionValue> roe$fzsdFunctions = Map.of();
        @Unique private boolean roe$deferredFzsd;
        @Unique private CompoundTag roe$appliedFzsd;

        @Inject(method = "create", at = @At("RETURN"))
        private static void roe$recordFzsdFunctions(CallbackInfoReturnable<CarpetScriptHost> callback) {
            var host = callback.getReturnValue();
            if (FixedFzsdScore.isPinnedHost(host)) {
                var data = ((CarpetWorldFiles.ScriptHostAccess) (Object) host).roe$moduleData().get(host.main);
                ((FixedFzsdScore.HostState) host).roe$setFzsdDefinitions(Map.copyOf(data.globalFunctions));
            }
        }

        @WrapOperation(method = "onClose", at = @At(value = "INVOKE", target =
                "Lcarpet/script/CarpetScriptHost;callNow(Lcarpet/script/value/FunctionValue;Ljava/util/List;)Lcarpet/script/value/Value;"))
        private Value roe$suppressFzsdClose(CarpetScriptHost host, FunctionValue function, List<Value> values,
                                          Operation<Value> original) {
            if (CheckpointRestart.isRestoringFzsdScore(host.scriptServer().server)
                    && roe$fzsdFunctions.get(FixedFzsdScore.CLOSE) == function) {
                return Value.NULL;
            }
            return original.call(host, function, values);
        }

        @Override
        public Map<String, FunctionValue> roe$fzsdDefinitions() {
            return roe$fzsdFunctions;
        }

        @Override
        public void roe$setFzsdDefinitions(Map<String, FunctionValue> definitions) {
            roe$fzsdFunctions = definitions;
        }

        @Override
        public Tag roe$fzsdDiskState() {
            return globalState;
        }

        @Override
        public int roe$fzsdSaveTimeout() {
            return saveTimeout;
        }

        @Override
        public boolean roe$fzsdStartDeferred() {
            return roe$deferredFzsd;
        }

        @Override
        public void roe$deferFzsdStart(boolean defer) {
            roe$deferredFzsd = defer;
        }

        @Override
        public CompoundTag roe$fzsdRestoredState() {
            return roe$appliedFzsd;
        }

        @Override
        public void roe$setFzsdRestoredState(CompoundTag state) {
            roe$appliedFzsd = state;
        }
    }

    @Mixin(value = CarpetScriptServer.class, remap = false)
    static abstract class FzsdLoad {
        @Inject(method = "getModule", at = @At("RETURN"), cancellable = true)
        private void roe$validateFzsdBeforeStartup(String name, boolean allowLibraries,
                                                  CallbackInfoReturnable<Module> callback) {
            var script = (CarpetScriptServer) (Object) this;
            if (FixedFzsdScore.APP.equals(name) && CheckpointRestart.isRestoringFzsdScore(script.server)
                    && !FixedFzsdScore.isPinnedModule(callback.getReturnValue())) {
                callback.setReturnValue(null);
            }
        }

        @WrapOperation(method = "addScriptHost", at = @At(value = "INVOKE", target =
                "Lcarpet/script/CarpetScriptHost;callNow(Lcarpet/script/value/FunctionValue;Ljava/util/List;)Lcarpet/script/value/Value;"))
        private Value roe$deferFzsdStartup(CarpetScriptHost host, FunctionValue function, List<Value> values,
                                          Operation<Value> original) {
            return FixedFzsdScore.deferStartup(host, function) ? Value.NULL : original.call(host, function, values);
        }
    }

    @Mixin(value = CarpetEventServer.Callback.class, remap = false)
    static abstract class FzsdCallbacks {
        @Inject(method = "execute", at = @At("HEAD"), cancellable = true)
        private void roe$skipRecoveredActorCallbacks(CommandSourceStack source, List<Value> values,
                                                      CallbackInfoReturnable<CarpetEventServer.CallbackResult> callback) {
            if (FixedFzsdScore.suppressActorCallback((CarpetEventServer.Callback) (Object) this)) {
                callback.setReturnValue(CarpetEventServer.CallbackResult.PASS);
            }
        }
    }

    @Mixin(value = CarpetEventServer.class, remap = false)
    static abstract class FzsdQueue {
        @Inject(method = "tick", at = @At("HEAD"), cancellable = true)
        private void roe$pauseScarpetScheduleDuringRecovery(CallbackInfo ci) {
            var events = (CarpetEventServer) (Object) this;
            if (CheckpointRestart.isRestoringFzsdScore(events.scriptServer.server)) {
                ci.cancel();
            }
        }
    }

    @Mixin(value = CarpetEventServer.ScheduledCall.class, remap = false)
    public interface FzsdScheduledCall extends FixedFzsdScore.ScheduledContext {
        @Override
        @Accessor("ctx")
        CarpetContext roe$fzsdContext();
    }

    @Mixin(value = NumericValue.class, remap = false)
    public interface FzsdNumeric extends FixedFzsdScore.NumericRepresentation {
        @Override
        @Accessor("longValue")
        Long roe$fzsdLongValue();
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
