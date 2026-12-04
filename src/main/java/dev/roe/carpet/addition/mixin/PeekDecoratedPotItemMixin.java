package dev.roe.carpet.addition.mixin;

import dev.roe.carpet.addition.peek.PeekCompatibility;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.entity.DecoratedPotBlockEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(DecoratedPotBlockEntity.class)
abstract class PeekDecoratedPotItemMixin {
    // Pot inventory operations can change the stored stack without calling BlockEntity.setChanged.
    @Inject(method = "setTheItem", at = @At("RETURN"))
    private void roe$potItemSet(ItemStack item, CallbackInfo callback) {
        PeekCompatibility.notifyContainerChanged(this);
    }

    @Inject(method = "splitTheItem", at = @At("RETURN"))
    private void roe$potItemSplit(int count, CallbackInfoReturnable<ItemStack> callback) {
        PeekCompatibility.notifyContainerChanged(this);
    }
}
