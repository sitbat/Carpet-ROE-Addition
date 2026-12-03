package dev.roe.carpet.addition.mixin.fixedorg;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.roe.carpet.addition.checkpoint.storage.OrgWorldFiles;
import java.io.File;
import java.nio.file.Path;
import java.util.HashSet;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.MinecraftServer;
import org.slf4j.Logger;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

public final class OrgDurabilityMixins {
    private OrgDurabilityMixins() {}

    @Mixin(targets = "boat.carpetorgaddition.periodic.ServerComponentCoordinator", remap = false)
    public static abstract class Coordinator {
        @Shadow(remap = false) @Final private MinecraftServer server;

        @Inject(method = "<init>", at = @At("HEAD"))
        private static void roe$bind(MinecraftServer server, CallbackInfo callback) {
            OrgWorldFiles.attach(server);
        }

        @Inject(method = "onServerStarted", at = @At("TAIL"))
        private void roe$ready(CallbackInfo callback) {
            OrgWorldFiles.ready(server);
        }
    }

    @Mixin(targets = "boat.carpetorgaddition.periodic.fakeplayer.PlayerSerializationManager", remap = false)
    public static abstract class Presets {
        @Shadow(remap = false) @Final private HashSet<?> serializers;

        @Inject(method = "<init>", at = @At("TAIL"))
        private void roe$bindPresets(MinecraftServer server, CallbackInfo callback) {
            OrgWorldFiles.bindPresets(server,
                    () -> serializers.size() > 2048
                            || serializers.stream().anyMatch(item -> ((OrgWorldFiles.Preset) item).roe$isDirty()));
        }

        @WrapOperation(method = "load",
                at = @At(value = "INVOKE", target = "Lorg/slf4j/Logger;warn(Ljava/lang/String;Ljava/lang/Throwable;)V"))
        private void roe$readFailed(Logger logger, String message, Throwable reason, Operation<Void> original) {
            OrgWorldFiles.nativeLoadFailed("fake-player presets");
            original.call(logger, message, reason);
        }
    }

    @Mixin(targets = "boat.carpetorgaddition.periodic.fakeplayer.FakePlayerSerializer", remap = false)
    public static abstract class Preset implements OrgWorldFiles.Preset {
        @Shadow(remap = false) private boolean isChanged;
        @Shadow(remap = false) private File file;

        @Override
        public boolean roe$isDirty() {
            return isChanged;
        }

        @WrapMethod(method = "save")
        private void roe$nativeSave(Operation<Void> original) {
            if (file == null) {
                original.call();
                return;
            }
            try (var mutation = OrgWorldFiles.begin(file.toPath(), "encode preset")) {
                original.call();
                mutation.succeeded();
            }
        }

        @WrapOperation(method = "remove", at = @At(value = "INVOKE", target = "Ljava/io/File;delete()Z"))
        private boolean roe$nativeDelete(File file, Operation<Boolean> original) {
            try (var mutation = OrgWorldFiles.begin(file.toPath(), "delete preset")) {
                boolean removed = original.call(file);
                if (removed) {
                    mutation.deleted();
                }
                return removed;
            }
        }
    }

    @Mixin(targets = "boat.carpetorgaddition.periodic.parcel.Parcel", remap = false)
    public static abstract class Parcel {
        @Shadow(remap = false) @Final private MinecraftServer server;

        @WrapMethod(method = "save")
        private void roe$nativeSave(Operation<Void> original) {
            try (var mutation = OrgWorldFiles.beginParcel(server, "encode parcel")) {
                original.call();
                mutation.succeeded();
            }
        }

        @WrapOperation(method = "save",
                at = @At(value = "INVOKE",
                        target = "Lnet/minecraft/nbt/NbtIo;write(Lnet/minecraft/nbt/CompoundTag;Ljava/nio/file/Path;)V"))
        private void roe$nativeWrite(CompoundTag data, Path file, Operation<Void> original) {
            try (var mutation = OrgWorldFiles.begin(file, "write parcel")) {
                original.call(data, file);
                mutation.succeeded();
            }
        }

        @WrapOperation(method = "delete", at = @At(value = "INVOKE", target = "Ljava/io/File;delete()Z"))
        private boolean roe$nativeDelete(File file, Operation<Boolean> original) {
            try (var mutation = OrgWorldFiles.begin(file.toPath(), "delete parcel")) {
                boolean removed = original.call(file);
                if (removed) {
                    mutation.deleted();
                }
                return removed;
            }
        }
    }

    @Mixin(targets = "boat.carpetorgaddition.periodic.parcel.ParcelManager", remap = false)
    public static abstract class Parcels {
        @WrapOperation(method = "init",
                at = @At(value = "INVOKE", target = "Lorg/slf4j/Logger;warn(Ljava/lang/String;Ljava/lang/Throwable;)V"))
        private void roe$badData(Logger logger, String message, Throwable reason, Operation<Void> original) {
            OrgWorldFiles.nativeLoadFailed("parcel data");
            original.call(logger, message, reason);
        }

        @WrapOperation(method = "init",
                at = @At(value = "INVOKE", target = "Lorg/slf4j/Logger;warn(Ljava/lang/String;Ljava/lang/Object;Ljava/lang/Object;)V"))
        private void roe$unreadable(Logger logger, String message, Object file, Object reason, Operation<Void> original) {
            OrgWorldFiles.nativeLoadFailed("parcel data");
            original.call(logger, message, file, reason);
        }
    }

    @Mixin(targets = "boat.carpetorgaddition.periodic.fakeplayer.FakePlayerResidents", remap = false)
    public static abstract class Residents {
        @WrapOperation(method = "lambda$new$2",
                at = @At(value = "INVOKE", target = "Lorg/slf4j/Logger;warn(Ljava/lang/String;Ljava/lang/Object;Ljava/lang/Object;)V"))
        private void roe$unreadable(Logger logger, String message, Object file, Object reason, Operation<Void> original) {
            OrgWorldFiles.nativeLoadFailed("fake-player resident history");
            original.call(logger, message, file, reason);
        }
    }
}
