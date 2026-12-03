package dev.roe.carpet.addition.mixin.fixedsyncmatica;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.roe.carpet.addition.checkpoint.storage.FixedSyncmatica;
import java.nio.file.Path;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.server.level.ServerPlayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;

/** Serializes the audited mod writers with the ROE snapshot generation. */
@Pseudo
@Mixin(targets = "ch.endte.syncmatica.Context", remap = false)
public abstract class SyncmaticaWriteMixin implements FixedSyncmatica.Guarded {
    @WrapMethod(method = {"startup", "shutdown", "loadConfiguration"})
    private void roe$contextWrite(Operation<Void> original) {
        FixedSyncmatica.beginMutation();
        try {
            original.call();
        } finally {
            FixedSyncmatica.endMutation();
        }
    }

    @Pseudo
    @Mixin(targets = "ch.endte.syncmatica.data.SyncmaticManager", remap = false)
    public abstract static class Index implements FixedSyncmatica.Guarded {
        @WrapMethod(method = "startup")
        private void roe$initializeIndex(Operation<Void> original) {
            FixedSyncmatica.beginMutation();
            try {
                original.call();
                FixedSyncmatica.initializeIndex(this);
            } finally {
                FixedSyncmatica.endMutation();
            }
        }

        @WrapMethod(method = {"shutdown", "saveServer", "loadServer"})
        private void roe$indexWrite(Operation<Void> original) {
            FixedSyncmatica.beginMutation();
            try {
                original.call();
            } finally {
                FixedSyncmatica.endMutation();
            }
        }

        @WrapMethod(method = {"addPlacement", "removePlacement", "updateServerPlacement"})
        private void roe$placementWrite(@Coerce Object placement, Operation<Void> original) {
            FixedSyncmatica.beginMutation();
            try {
                FixedSyncmatica.invalidateIndex(this);
                original.call(placement);
            } finally {
                FixedSyncmatica.endMutation();
            }
        }

        @WrapOperation(method = "saveServer", at = @At(value = "INVOKE",
                target = "Lcom/google/gson/Gson;toJson(Lcom/google/gson/JsonElement;)Ljava/lang/String;"))
        private String roe$reuseNativeIndexEncoding(Gson gson, JsonElement index, Operation<String> original) {
            String encoded = original.call(gson, index);
            FixedSyncmatica.recordEncodedIndex(this, encoded);
            return encoded;
        }
    }

    @Pseudo
    @Mixin(targets = "ch.endte.syncmatica.communication.CommunicationManager", remap = false)
    public abstract static class Incoming implements FixedSyncmatica.Guarded {
        @WrapMethod(method = "onPacket")
        private void roe$incoming(@Coerce Object partner, @Coerce Object packet, FriendlyByteBuf data, Operation<Void> original) {
            FixedSyncmatica.beginMutation();
            try {
                original.call(partner, packet, data);
            } finally {
                FixedSyncmatica.endMutation();
            }
        }

        @WrapMethod(method = {"download", "setModifier"})
        private void roe$startExchange(@Coerce Object placement, @Coerce Object partner, Operation<Void> original) {
            FixedSyncmatica.beginMutation();
            try {
                original.call(placement, partner);
            } finally {
                FixedSyncmatica.endMutation();
            }
        }

        @WrapMethod(method = "setDownloadState")
        private void roe$downloadState(@Coerce Object placement, boolean active, Operation<Void> original) {
            FixedSyncmatica.beginMutation();
            try {
                original.call(placement, active);
            } finally {
                FixedSyncmatica.endMutation();
            }
        }
    }

    @Pseudo
    @Mixin(targets = "ch.endte.syncmatica.communication.ServerCommunicationManager", remap = false)
    public abstract static class ServerExchange {
        @WrapMethod(method = "onPlayerJoin")
        private void roe$registerTransferPeer(@Coerce Object partner, ServerPlayer player, Operation<Void> original) {
            FixedSyncmatica.beginMutation();
            try {
                original.call(partner, player);
            } finally {
                FixedSyncmatica.endMutation();
            }
        }

        @WrapMethod(method = {"onPlayerLeave", "handleExchange"})
        private void roe$completeTransfer(@Coerce Object partner, Operation<Void> original) {
            FixedSyncmatica.beginMutation();
            try {
                original.call(partner);
            } finally {
                FixedSyncmatica.endMutation();
            }
        }
    }

    @Pseudo
    @Mixin(targets = "ch.endte.syncmatica.data.FileStorage", remap = false)
    public abstract static class BlobCreation {
        @WrapMethod(method = "createLocalLitematic")
        private Path roe$initializeFile(@Coerce Object placement, Operation<Path> original) {
            FixedSyncmatica.beginMutation();
            try {
                return original.call(placement);
            } finally {
                FixedSyncmatica.endMutation();
            }
        }
    }

    @Pseudo
    @Mixin(targets = "ch.endte.syncmatica.communication.exchange.DownloadExchange", remap = false)
    public abstract static class BlobWrite {
        @WrapMethod(method = "handle")
        private void roe$writeChunk(@Coerce Object packet, FriendlyByteBuf data, Operation<Void> original) {
            FixedSyncmatica.beginMutation();
            try {
                original.call(packet, data);
            } finally {
                FixedSyncmatica.endMutation();
            }
        }

        @WrapMethod(method = "onClose")
        private void roe$finishFile(Operation<Void> original) {
            FixedSyncmatica.beginMutation();
            try {
                original.call();
            } finally {
                FixedSyncmatica.endMutation();
            }
        }
    }
}
