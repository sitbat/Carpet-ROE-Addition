package dev.roe.carpet.addition.mixin.nativegcaams;

import com.google.gson.Gson;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.mojang.serialization.Codec;
import com.mojang.serialization.DataResult;
import com.mojang.serialization.DynamicOps;
import com.mojang.serialization.JsonOps;
import dev.roe.carpet.addition.checkpoint.storage.GcaAmsOwners;
import dev.roe.carpet.addition.checkpoint.storage.GcaNativeFiles;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import net.minecraft.server.MinecraftServer;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Pseudo
@Mixin(targets = "dev.dubhe.gugle.carpet.config.GcaConfig", remap = false)
abstract class GcaConfigOwnerMixin implements GcaNativeFiles.ConfigOwner {
    @Shadow(remap = false) @Final private static Gson GSON;
    @Shadow(remap = false) @Final private String filename;
    @Shadow(remap = false) @Final private Map<String, ?> contents;
    @Shadow(remap = false) @Final private Codec<?> codec;
    @Shadow(remap = false) private MinecraftServer server;

    @Unique private MinecraftServer roe$loadedFor;
    @Unique private boolean roe$decoded;
    @Unique private boolean roe$written;

    @WrapMethod(method = "tryInit(Lnet/minecraft/server/MinecraftServer;)V")
    private void roe$loadOwner(MinecraftServer target, Operation<Void> original) {
        if (target == server || !GcaAmsOwners.gcaName(filename)) {
            original.call(target);
            return;
        }
        GcaAmsOwners.attach(target);
        var operation = GcaAmsOwners.beginGca(target, filename);
        roe$decoded = false;
        roe$loadedFor = null;
        boolean completed = false;
        try {
            original.call(target);
            completed = roe$decoded && target.isSameThread() && server == target;
            if (completed) {
                roe$loadedFor = target;
            }
        } finally {
            if (operation != null) {
                operation.completeGca(completed);
            }
        }
    }

    @Redirect(method = "tryInit(Lnet/minecraft/server/MinecraftServer;)V", at = @At(value = "INVOKE",
            target = "Lcom/mojang/serialization/Codec;parse(Lcom/mojang/serialization/DynamicOps;Ljava/lang/Object;)Lcom/mojang/serialization/DataResult;"))
    private <T, I> DataResult<T> roe$observeConfigParse(Codec<T> nativeCodec, DynamicOps<I> ops, I input) {
        DataResult<T> result = nativeCodec.parse(ops, input);
        roe$decoded = result.error().isEmpty() && result.result().isPresent();
        return result;
    }

    @WrapMethod(method = "setDirty")
    private void roe$observeNativeWrite(Operation<Void> original) {
        var operation = GcaAmsOwners.beginGca(server, filename);
        if (operation == null) {
            original.call();
            return;
        }
        roe$written = false;
        boolean completed = false;
        try {
            original.call();
            completed = roe$written && server.isSameThread();
            if (completed) {
                roe$loadedFor = server;
            }
        } finally {
            operation.completeGca(completed);
        }
    }

    @Inject(method = "setDirty", at = @At(value = "INVOKE", shift = At.Shift.AFTER,
            target = "Ljava/nio/file/Files;writeString(Ljava/nio/file/Path;Ljava/lang/CharSequence;Ljava/nio/charset/Charset;[Ljava/nio/file/OpenOption;)Ljava/nio/file/Path;"))
    private void roe$observeWriteReturned(CallbackInfo callback) {
        roe$written = true;
    }

    @Inject(method = {"update(Ldev/dubhe/gugle/carpet/config/IConfigNode;Z)V", "set", "clear", "close"}, at = @At("HEAD"))
    private void roe$trackConfigMutation(CallbackInfo callback) {
        GcaAmsOwners.gcaThread(server, filename);
    }

    @Inject(method = "remove", at = @At("HEAD"))
    private void roe$trackConfigRemoval(CallbackInfoReturnable<?> callback) {
        GcaAmsOwners.gcaThread(server, filename);
    }

    @Override
    public final void roe$verifyConfigOwner(MinecraftServer owner, String expected) throws IOException {
        if (!filename.equals(expected) || !owner.isSameThread() || server != owner || roe$loadedFor != owner) {
            throw new IOException("No verified GCA native config owner for " + expected);
        }
    }

    @Override
    public final byte[] roe$freezeConfig(MinecraftServer owner, String expected,
                                         int maxEntries, int maxBytes) throws IOException {
        roe$verifyConfigOwner(owner, expected);
        if (contents.size() > maxEntries) {
            throw new IOException("GCA config entry budget exceeded: " + expected);
        }
        @SuppressWarnings("unchecked")
        var nativeCodec = (Codec<Map<String, ?>>) codec;
        var encoded = nativeCodec.encodeStart(JsonOps.INSTANCE, contents).result()
                .orElseThrow(() -> new IOException("GCA config codec failed: " + expected));
        byte[] bytes = GSON.toJson(encoded).getBytes(StandardCharsets.UTF_8);
        roe$verifyConfigOwner(owner, expected);
        if (bytes.length > maxBytes) {
            throw new IOException("GCA config byte budget exceeded: " + expected);
        }
        return bytes;
    }
}
