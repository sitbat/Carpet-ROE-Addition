package dev.roe.carpet.addition.mixin.fixedc2me;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.roe.carpet.addition.checkpoint.storage.inventory.InventoryRosterCut;
import java.nio.file.CopyOption;
import java.nio.file.LinkOption;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import net.minecraft.server.MinecraftServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Pseudo
@Mixin(targets = "com.remrin.inventorysync.server.InventorySyncServer", remap = false)
public abstract class InventoryRosterMixin {
    @Shadow(remap = false) private MinecraftServer server;
    @Shadow(remap = false) private Path rosterFile;
    @Shadow(remap = false) private boolean rosterDirty;

    @Inject(method = "startRuntime", at = @At("HEAD"))
    private void roe$bind(MinecraftServer started, CallbackInfo callback) {
        InventoryRosterCut.bind(started, () -> rosterDirty);
    }

    @Inject(method = "startRuntime", at = @At("TAIL"))
    private void roe$ready(MinecraftServer started, CallbackInfo callback) {
        InventoryRosterCut.ready(started);
    }

    @Inject(method = "stop", at = @At("TAIL"))
    private void roe$stop(CallbackInfo callback) {
        InventoryRosterCut.stop(server);
    }

    @WrapMethod(method = "loadRoster")
    private void roe$observeNativeLoad(Operation<Void> original) {
        var attempt = InventoryRosterCut.begin(server, rosterFile, true);
        boolean completed = false;
        try {
            original.call();
            completed = true;
        } finally {
            InventoryRosterCut.finish(attempt, completed);
        }
    }

    @WrapOperation(method = "loadRoster",
            at = @At(value = "INVOKE", target = "Ljava/nio/file/Files;exists(Ljava/nio/file/Path;[Ljava/nio/file/LinkOption;)Z"))
    private boolean roe$rosterExists(Path file, LinkOption[] options, Operation<Boolean> original) {
        boolean exists = original.call(file, options);
        if (!exists) {
            InventoryRosterCut.provedMissing(file);
        }
        return exists;
    }

    @WrapOperation(method = "loadRoster",
            at = @At(value = "INVOKE", target = "Ljava/nio/file/Files;readString(Ljava/nio/file/Path;)Ljava/lang/String;"))
    private String roe$rosterRead(Path file, Operation<String> original) {
        String text = original.call(file);
        InventoryRosterCut.observedRead(file, text);
        return text;
    }

    @WrapMethod(method = "saveRoster")
    private void roe$observeNativeSave(Operation<Void> original) {
        if (!rosterDirty || rosterFile == null) {
            original.call();
            return;
        }
        var attempt = InventoryRosterCut.begin(server, rosterFile, false);
        boolean completed = false;
        try {
            original.call();
            completed = !rosterDirty;
        } finally {
            InventoryRosterCut.finish(attempt, completed);
        }
    }

    @WrapOperation(method = "saveRoster",
            at = @At(value = "INVOKE",
                    target = "Ljava/nio/file/Files;writeString(Ljava/nio/file/Path;Ljava/lang/CharSequence;[Ljava/nio/file/OpenOption;)Ljava/nio/file/Path;"))
    private Path roe$observeTemporary(Path file, CharSequence text, OpenOption[] options, Operation<Path> original) {
        Path written = original.call(file, text, options);
        InventoryRosterCut.observedWrite(file, text);
        return written;
    }

    @WrapOperation(method = "saveRoster", allow = 2, require = 2,
            at = @At(value = "INVOKE",
                    target = "Ljava/nio/file/Files;move(Ljava/nio/file/Path;Ljava/nio/file/Path;[Ljava/nio/file/CopyOption;)Ljava/nio/file/Path;"))
    private Path roe$observePublish(Path from, Path to, CopyOption[] options, Operation<Path> original) {
        Path result = original.call(from, to, options);
        InventoryRosterCut.published(from, to);
        return result;
    }

    @WrapMethod(method = "saveConfig")
    private void roe$observeRelatedConfigWrite(Operation<Void> original) {
        boolean completed = false;
        try {
            original.call();
            completed = true;
        } finally {
            if (completed) {
                InventoryRosterCut.configWriteSucceeded(server);
            } else {
                InventoryRosterCut.configWriteFailed(server);
            }
        }
    }
}
