package dev.roe.carpet.addition.mixin;

import com.mojang.logging.LogUtils;
import dev.roe.carpet.addition.CarpetRoeAddition;
import dev.roe.carpet.addition.collection.BlockEntityTickerList;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.TickingBlockEntity;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Level.class)
abstract class LevelMixin {
    @Shadow @Final @Mutable
    protected List<TickingBlockEntity> blockEntityTickers;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void carpetRoe$installTickerList(CallbackInfo callback) {
        if (!((Object) this instanceof ServerLevel)) {
            return;
        }
        if (blockEntityTickers.getClass() != ArrayList.class) {
            LogUtils.getLogger().warn("Carpet ROE Addition kept the active ticker list supplied by another mod: {}",
                    blockEntityTickers.getClass().getName());
            return;
        }
        blockEntityTickers = new BlockEntityTickerList<>(CarpetRoeAddition::fastRemovalEnabled, blockEntityTickers);
    }
}
