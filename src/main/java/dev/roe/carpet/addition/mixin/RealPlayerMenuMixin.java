package dev.roe.carpet.addition.mixin;

import dev.roe.carpet.addition.realplayer.RealPlayerSessions;
import net.minecraft.network.protocol.game.ServerboundContainerClickPacket;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.inventory.ContainerInput;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ServerGamePacketListenerImpl.class)
abstract class RealPlayerMenuMixin {
    @Unique
    private static final String ROE_SERVER_THREAD = "Lnet/minecraft/network/protocol/PacketUtils;"
            + "ensureRunningOnSameThread(Lnet/minecraft/network/protocol/Packet;"
            + "Lnet/minecraft/network/PacketListener;Lnet/minecraft/server/level/ServerLevel;)V";
    @Unique
    private static final String ROE_GCA_INVENTORY = "dev.dubhe.gugle.carpet.tools.player.PlayerInventoryContainer";
    @Unique
    private static final String ROE_GCA_ENDER_CHEST = "dev.dubhe.gugle.carpet.tools.player.PlayerEnderChestContainer";
    @Unique
    private static final int ROE_GCA_CONTAINER_SLOTS = 54;

    @Shadow
    public ServerPlayer player;

    @Inject(method = "handleContainerClick", at = @At(value = "INVOKE", target = ROE_SERVER_THREAD,
            shift = At.Shift.AFTER), cancellable = true)
    private void roe$guardRealPlayerInventoryClick(ServerboundContainerClickPacket packet, CallbackInfo callback) {
        if (!RealPlayerSessions.isViewingManagedMenu(player) || player.containerMenu.containerId != packet.containerId()) {
            return;
        }
        if (!RealPlayerSessions.canModifyOpenMenu(player)) {
            player.closeContainer();
            callback.cancel();
        } else if (!roe$isManagedInventoryClickAllowed(packet)) {
            player.containerMenu.sendAllDataToRemote();
            callback.cancel();
        }
    }

    @Inject(method = {"handleContainerButtonClick", "handlePlaceRecipe"}, at = @At(value = "INVOKE",
            target = ROE_SERVER_THREAD, shift = At.Shift.AFTER), cancellable = true)
    private void roe$blockManagedMenuActions(CallbackInfo callback) {
        if (RealPlayerSessions.isViewingManagedMenu(player)) {
            callback.cancel();
        }
    }

    @Unique
    private boolean roe$isManagedInventoryClickAllowed(ServerboundContainerClickPacket packet) {
        if (!(player.containerMenu instanceof ChestMenu menu) || menu.getRowCount() != 6) {
            return false;
        }

        ContainerInput input = packet.containerInput();
        int slot = packet.slotNum();
        // These operations can affect GCA control slots other than the packet's named slot.
        if (input == ContainerInput.PICKUP_ALL || input == ContainerInput.QUICK_CRAFT || input == ContainerInput.CLONE
                || (input == ContainerInput.QUICK_MOVE && slot >= ROE_GCA_CONTAINER_SLOTS)) {
            return false;
        }

        return switch (menu.getContainer().getClass().getName()) {
            case ROE_GCA_INVENTORY -> slot < 0 || (slot >= 1 && slot <= 4) || slot == 7 || slot >= 18;
            case ROE_GCA_ENDER_CHEST -> slot < 0 || slot >= 27;
            default -> false;
        };
    }
}
