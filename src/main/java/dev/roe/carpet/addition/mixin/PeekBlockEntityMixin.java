package dev.roe.carpet.addition.mixin;

import dev.roe.carpet.addition.peek.PeekCompatibility;
import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundBlockEntityDataPacket;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.ShulkerBoxBlockEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(BlockEntity.class)
abstract class PeekBlockEntityMixin {
    @Inject(method = "getUpdateTag", at = @At("RETURN"), cancellable = true)
    private void roe$shulkerTag(HolderLookup.Provider registries, CallbackInfoReturnable<CompoundTag> callback) {
        if (!PeekCompatibility.enabled() || !((Object) this instanceof ShulkerBoxBlockEntity shulker)) {
            return;
        }
        CompoundTag saved = shulker.saveCustomOnly(registries);
        CompoundTag update = callback.getReturnValue().copy();
        // An explicit empty list also makes the client clear a box that was emptied.
        update.put("Items", saved.getListOrEmpty("Items"));
        var name = saved.get("CustomName");
        if (name != null) {
            update.put("CustomName", name);
        }
        callback.setReturnValue(update);
    }

    @Inject(method = "getUpdatePacket", at = @At("RETURN"), cancellable = true)
    private void roe$shulkerPacket(CallbackInfoReturnable<Packet<ClientGamePacketListener>> callback) {
        if (PeekCompatibility.enabled() && callback.getReturnValue() == null
                && (Object) this instanceof ShulkerBoxBlockEntity shulker && shulker.getLevel() != null) {
            callback.setReturnValue(ClientboundBlockEntityDataPacket.create(shulker));
        }
    }

    @Inject(method = "setChanged()V", at = @At("TAIL"))
    private void roe$changedContainer(CallbackInfo callback) {
        PeekCompatibility.notifyContainerChanged(this);
    }
}
