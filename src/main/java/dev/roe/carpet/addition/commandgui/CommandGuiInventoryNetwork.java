package dev.roe.carpet.addition.commandgui;

import dev.roe.carpet.addition.commandgui.inventory.CommandGuiInventory;
import dev.roe.carpet.addition.commandgui.inventory.InventoryPolicy;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import net.fabricmc.fabric.api.networking.v1.ClientboundPlayChannelEvents;
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerPlayer;

final class CommandGuiInventoryNetwork {
    private static final int REQUEST_LIMIT = 16 * 1024;
    private static final int BLACKLIST_LIMIT = 4096;
    private static boolean inventoryReceivers;

    private CommandGuiInventoryNetwork() {}

    static void registerCodecs() {
        var inbound = PayloadTypeRegistry.serverboundPlay();
        var outbound = PayloadTypeRegistry.clientboundPlay();
        inbound.register(Request.TYPE, Request.CODEC);
        inbound.register(Recall.TYPE, Recall.CODEC);
        outbound.register(Part.TYPE, Part.CODEC);
        outbound.register(Blacklist.TYPE, Blacklist.CODEC);
        outbound.register(Result.TYPE, Result.CODEC);
        ClientboundPlayChannelEvents.REGISTER.register((listener, sender, server, channels) -> {
            if (channels.contains(Blacklist.TYPE.id())) {
                server.execute(() -> CommandGuiFeatures.sendBlacklist(listener.getPlayer()));
            }
        });
    }

    static void registerDisconnectHook() {
        ServerPlayConnectionEvents.DISCONNECT.register((listener, server) ->
                server.execute(() -> CommandGuiFeatures.disconnected(server, listener.getPlayer())));
    }

    static boolean enable() {
        if (inventoryReceivers) {
            return true;
        }
        boolean request = ServerPlayNetworking.registerGlobalReceiver(Request.TYPE, (message, context) -> {
            if (message.json().getBytes(StandardCharsets.UTF_8).length <= REQUEST_LIMIT) {
                CommandGuiFeatures.inventoryRequest(context.server(), context.player(), message.json());
            }
        });
        if (!request) {
            return false;
        }
        if (!ServerPlayNetworking.registerGlobalReceiver(Recall.TYPE, (message, context) ->
                CommandGuiFeatures.supplyRequest(context.server(), context.player(), message.request()))) {
            ServerPlayNetworking.unregisterGlobalReceiver(Request.TYPE.id());
            return false;
        }
        inventoryReceivers = true;
        return true;
    }

    static void disable() {
        if (inventoryReceivers) {
            ServerPlayNetworking.unregisterGlobalReceiver(Recall.TYPE.id());
            ServerPlayNetworking.unregisterGlobalReceiver(Request.TYPE.id());
            inventoryReceivers = false;
        }
    }

    static final CommandGuiInventory.Sender INVENTORY_SENDER = new CommandGuiInventory.Sender() {
        @Override
        public boolean available(ServerPlayer viewer) {
            return ServerPlayNetworking.canSend(viewer, Part.TYPE);
        }

        @Override
        public void send(ServerPlayer viewer, long transferId, int partIndex, int partCount,
                         int totalBytes, byte[] bytes) {
            if (available(viewer)) {
                ServerPlayNetworking.send(viewer, new Part(transferId, partIndex, partCount, totalBytes, bytes.clone()));
            }
        }
    };

    static boolean acceptsSupplyResults(ServerPlayer viewer) {
        return ServerPlayNetworking.canSend(viewer, Result.TYPE);
    }

    static void sendSupplyResult(ServerPlayer viewer, UUID request, InventoryPolicy.SupplyResult result) {
        if (acceptsSupplyResults(viewer)) {
            String reason = result.reason();
            if (reason.length() > 256) {
                reason = reason.substring(0, 256);
            }
            ServerPlayNetworking.send(viewer, new Result(request, result.outcome(), reason));
        }
    }

    static void sendBlacklist(ServerPlayer viewer, boolean ready, List<String> names) {
        if (ServerPlayNetworking.canSend(viewer, Blacklist.TYPE)) {
            ServerPlayNetworking.send(viewer, new Blacklist(ready, List.copyOf(names)));
        }
    }

    private static <T extends CustomPacketPayload> CustomPacketPayload.Type<T> channel(String name) {
        return new CustomPacketPayload.Type<>(Identifier.fromNamespaceAndPath("commandgui_sync", name));
    }

    private record Request(String json) implements CustomPacketPayload {
        private static final Type<Request> TYPE = channel("request");
        private static final StreamCodec<RegistryFriendlyByteBuf, Request> CODEC = StreamCodec.of(
                (buffer, payload) -> buffer.writeUtf(payload.json, REQUEST_LIMIT),
                buffer -> new Request(buffer.readUtf(REQUEST_LIMIT)));

        @Override public Type<Request> type() { return TYPE; }
    }

    private record Part(long transferId, int index, int count, int totalBytes, byte[] bytes) implements CustomPacketPayload {
        private static final int PART_SIZE = 24 * 1024;
        private static final Type<Part> TYPE = channel("data");
        private static final StreamCodec<RegistryFriendlyByteBuf, Part> CODEC = StreamCodec.of(
                (buffer, part) -> {
                    buffer.writeLong(part.transferId);
                    buffer.writeVarInt(part.index);
                    buffer.writeVarInt(part.count);
                    buffer.writeVarInt(part.totalBytes);
                    buffer.writeByteArray(part.bytes);
                }, buffer -> new Part(buffer.readLong(), buffer.readVarInt(), buffer.readVarInt(),
                        buffer.readVarInt(), buffer.readByteArray(PART_SIZE)));

        @Override public Type<Part> type() { return TYPE; }
    }

    private record Recall(InventoryPolicy.SupplyRequest request) implements CustomPacketPayload {
        private static final Type<Recall> TYPE = channel("supply_recall");
        private static final StreamCodec<RegistryFriendlyByteBuf, Recall> CODEC = StreamCodec.of(
                (buffer, payload) -> {
                    var request = payload.request;
                    buffer.writeUUID(request.request());
                    buffer.writeUUID(request.holder());
                    buffer.writeUtf(request.name(), 16);
                    buffer.writeVarInt(request.action());
                    buffer.writeUtf(request.dimension(), 255);
                    buffer.writeDouble(request.x());
                    buffer.writeDouble(request.y());
                    buffer.writeDouble(request.z());
                }, buffer -> new Recall(new InventoryPolicy.SupplyRequest(buffer.readUUID(), buffer.readUUID(),
                        buffer.readUtf(16), buffer.readVarInt(), buffer.readUtf(255),
                        buffer.readDouble(), buffer.readDouble(), buffer.readDouble())));

        @Override public Type<Recall> type() { return TYPE; }
    }

    private record Result(UUID request, int outcome, String reason) implements CustomPacketPayload {
        private static final Type<Result> TYPE = channel("supply_result");
        private static final StreamCodec<RegistryFriendlyByteBuf, Result> CODEC = StreamCodec.of(
                (buffer, result) -> {
                    buffer.writeUUID(result.request);
                    buffer.writeVarInt(result.outcome);
                    buffer.writeUtf(result.reason, 256);
                }, buffer -> new Result(buffer.readUUID(), buffer.readVarInt(), buffer.readUtf(256)));

        @Override public Type<Result> type() { return TYPE; }
    }

    private record Blacklist(boolean ready, List<String> names) implements CustomPacketPayload {
        private static final Type<Blacklist> TYPE = channel("supply_blacklist");
        private static final StreamCodec<RegistryFriendlyByteBuf, Blacklist> CODEC = StreamCodec.of(
                (buffer, snapshot) -> {
                    buffer.writeBoolean(snapshot.ready);
                    buffer.writeVarInt(snapshot.names.size());
                    for (String name : snapshot.names) {
                        buffer.writeUtf(name, 16);
                    }
                }, Blacklist::decode);

        private static Blacklist decode(RegistryFriendlyByteBuf buffer) {
            boolean ready = buffer.readBoolean();
            int size = buffer.readVarInt();
            if (size < 0 || size > BLACKLIST_LIMIT) {
                throw new IllegalArgumentException("Invalid supply blacklist count");
            }
            var names = new ArrayList<String>(size);
            for (int i = 0; i < size; i++) {
                names.add(buffer.readUtf(16));
            }
            return new Blacklist(ready, List.copyOf(names));
        }

        @Override public Type<Blacklist> type() { return TYPE; }
    }
}
