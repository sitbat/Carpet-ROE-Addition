package dev.roe.carpet.addition.mixin.fixedc2me;

import dev.roe.carpet.addition.checkpoint.storage.FixedC2meTerrain;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.storage.SerializableChunkData;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Pseudo
@Mixin(targets = "com.ishland.c2me.rewrites.chunksystem.common.statuses.ReadFromDisk", remap = false)
abstract class FixedC2meDiskMixin {
    @Unique private static final String ROE_SET = "Ljava/util/concurrent/atomic/AtomicReference;set(Ljava/lang/Object;)V";
    @Unique private static final String ROE_COPY = "Lnet/minecraft/world/level/chunk/storage/SerializableChunkData;"
            + "copyOf(Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/level/chunk/ChunkAccess;)"
            + "Lnet/minecraft/world/level/chunk/storage/SerializableChunkData;";

    @Inject(method = "lambda$finalizeLoading$3", at = @At(value = "INVOKE", target = ROE_SET, shift = At.Shift.AFTER))
    private static void roe$diskPublished(@Coerce Object context, ProtoChunk chunk, CallbackInfo callback) {
        FixedC2meTerrain.onPublication(context, "disk");
    }

    @Inject(method = "lambda$invokeInitialChunkRead$1", at = @At("HEAD"))
    private void roe$bindNativeRead(@Coerce Object context, Optional<CompoundTag> incoming,
                                    CallbackInfoReturnable<?> callback) {
        FixedC2meTerrain.onDiskPayload(context, incoming);
    }

    @Inject(method = "lambda$preDowngradeFromThis$1", at = @At(value = "NEW", target = "java/util/concurrent/CancellationException"))
    private void roe$cancelled(@Coerce Object context, @Coerce Object cancellation, @Coerce Object observer,
                                CallbackInfo callback) {
        FixedC2meTerrain.onCancel(context);
    }

    @Inject(method = "lambda$downgradeFromThis$0", at = @At("HEAD"))
    private void roe$beforeAnyDetach(@Coerce Object context, AtomicBoolean loaded, CallbackInfoReturnable<?> callback) {
        FixedC2meTerrain.beginUnload(context);
    }

    @Redirect(method = "asyncSave", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/chunk/ChunkAccess;tryMarkSaved()Z"))
    private boolean roe$markNativeDecision(ChunkAccess chunk, @Coerce Object context, ChunkAccess originalChunk) {
        boolean dirty = chunk.tryMarkSaved();
        FixedC2meTerrain.afterClaim(dirty, context);
        return dirty;
    }

    @Redirect(method = "asyncSave", at = @At(value = "INVOKE", target = ROE_COPY))
    private SerializableChunkData roe$detachNativeDirect(ServerLevel level, ChunkAccess chunk) {
        return roe$copy(level, chunk);
    }

    @Redirect(method = "lambda$asyncSave$0", at = @At(value = "INVOKE", target = ROE_COPY))
    private static SerializableChunkData roe$detachNativeScoped(ServerLevel level, ChunkAccess chunk) {
        return roe$copy(level, chunk);
    }

    @Unique
    private static SerializableChunkData roe$copy(ServerLevel level, ChunkAccess chunk) {
        var snapshot = SerializableChunkData.copyOf(level, chunk);
        FixedC2meTerrain.bindUnloadSnapshot(level, snapshot);
        return snapshot;
    }

    @Inject(method = "lambda$downgradeFromThis$0", at = @At(value = "INVOKE", target = ROE_SET))
    private void roe$commitDetach(@Coerce Object context, AtomicBoolean loaded, CallbackInfoReturnable<?> callback) {
        FixedC2meTerrain.commitUnload(context);
    }

    @Inject(method = "lambda$asyncSave$1", at = @At("RETURN"))
    private void roe$nativePayload(@Coerce Object context, SerializableChunkData snapshot,
                                    CallbackInfoReturnable<?> callback) {
        FixedC2meTerrain.finishUnloadSnapshot(snapshot, callback.getReturnValue());
    }
}
