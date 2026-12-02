package dev.roe.carpet.addition.mixin;

import net.minecraft.core.NonNullList;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.entity.ShulkerBoxBlockEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(ShulkerBoxBlockEntity.class)
public interface PeekShulkerInventoryAccess {
    @Accessor("itemStacks")
    NonNullList<ItemStack> roe$getPreviewItems();
}
