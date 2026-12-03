package dev.roe.carpet.addition.mixin.nativetis;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.roe.carpet.addition.checkpoint.storage.TisWorldFiles;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadPoolExecutor;
import net.minecraft.server.dedicated.DedicatedServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

final class TisOwnerMixins {
    private static final String LOG_ERROR = "Lorg/slf4j/Logger;error(Ljava/lang/String;Ljava/lang/Throwable;)V";

    @Mixin(DedicatedServer.class)
    static class ServerStartup {
        @Inject(method = "initServer", at = @At("HEAD"))
        private void roe$observeConfigBeforeWorldSetup(CallbackInfoReturnable<Boolean> callback) {
            TisWorldFiles.attach((DedicatedServer) (Object) this);
        }
    }

    @Pseudo
    @Mixin(targets = "carpettisaddition.helpers.rule.persistentLoggerSubscription.LoggerSubscriptionStorage", remap = false)
    static class LoggerStorage {
        @WrapOperation(method = "save", at = @At(value = "INVOKE",
                target = "Ljava/util/concurrent/ThreadPoolExecutor;submit(Ljava/lang/Runnable;)Ljava/util/concurrent/Future;"))
        private Future<?> roe$observeNativeSubmission(ThreadPoolExecutor executor, Runnable task,
                                                       Operation<Future<?>> original) {
            return original.call(executor, TisWorldFiles.observeLoggerTask(task));
        }

        @Inject(method = "load", at = @At(value = "INVOKE", target = LOG_ERROR))
        private void roe$nativeLoadFailed(CallbackInfo callback) {
            TisWorldFiles.nativeFailure("logger read");
        }

        @Inject(method = "__save", at = @At(value = "INVOKE", target = LOG_ERROR), require = 2)
        private void roe$nativeSaveFailed(CallbackInfo callback) {
            TisWorldFiles.nativeFailure("logger write");
        }
    }

    @Pseudo
    @Mixin(targets = "carpettisaddition.commands.lifetime.recorder.LifetimeRecorderConfig", remap = false)
    static class RecorderConfig {
        @Inject(method = "load", at = @At(value = "INVOKE", target = LOG_ERROR))
        private static void roe$nativeLoadFailed(CallbackInfoReturnable<?> callback) {
            TisWorldFiles.nativeFailure("lifetime configuration read");
        }

        @Inject(method = "save", at = @At(value = "INVOKE", target = LOG_ERROR))
        private void roe$nativeSaveFailed(CallbackInfo callback) {
            TisWorldFiles.nativeFailure("lifetime configuration write");
        }
    }

    @Pseudo
    @Mixin(targets = "carpettisaddition.commands.lifetime.recorder.RecordWriterThread", remap = false)
    static class Recorder {
        @Inject(method = "<init>", at = @At(value = "INVOKE", target = "Ljava/lang/Thread;start()V"))
        private void roe$trackWriterIntent(Path path, @Coerce Object config, @Coerce Object stop, CallbackInfo callback) {
            TisWorldFiles.beginRecorder(path);
        }

        @WrapOperation(method = "writerThreadImpl", at = @At(value = "INVOKE",
                target = "Ljava/nio/file/Files;newOutputStream(Ljava/nio/file/Path;[Ljava/nio/file/OpenOption;)Ljava/io/OutputStream;"))
        private OutputStream roe$verifyOutputOwner(Path path, OpenOption[] options, Operation<OutputStream> original)
                throws IOException {
            TisWorldFiles.beforeRecorderOpen(path);
            try {
                OutputStream output = original.call(path, options);
                TisWorldFiles.recorderOpened(path);
                return output;
            } catch (RuntimeException | Error failure) {
                TisWorldFiles.nativeFailure("lifetime output open");
                throw failure;
            }
        }

        @Inject(method = "writerThreadImpl", at = @At(value = "INVOKE", target =
                "Lorg/slf4j/Logger;error(Ljava/lang/String;Ljava/lang/Object;Ljava/lang/Object;)V"))
        private void roe$nativeWriteFailed(CallbackInfo callback) {
            TisWorldFiles.nativeFailure("lifetime record write");
        }
    }
}
