package dev.roe.carpet.addition.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import dev.roe.carpet.addition.realplayer.RealPlayerSessions;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Player.class)
abstract class RealPlayerInteractionMixin {
    @Inject(method = "touch", at = @At("HEAD"), cancellable = true)
    private void roe$preventRealPlayerPickup(Entity entity, CallbackInfo callback) {
        if ((Object) this instanceof ServerPlayer player && RealPlayerSessions.isManaged(player)) {
            callback.cancel();
        }
    }

    @WrapMethod(method = "interactOn")
    private InteractionResult roe$guardRealPlayerInteraction(
            Entity entity, InteractionHand hand, Vec3 location, Operation<InteractionResult> original) {
        if (!((Object) this instanceof ServerPlayer actor) || !(entity instanceof ServerPlayer target)
                || !RealPlayerSessions.isManaged(target)) {
            return original.call(entity, hand, location);
        }
        if (!RealPlayerSessions.canAccess(actor, target)) {
            return InteractionResult.CONSUME;
        }

        AbstractContainerMenu previousMenu = actor.containerMenu;
        try {
            return original.call(entity, hand, location);
        } finally {
            if (actor.containerMenu != previousMenu && actor.containerMenu != actor.inventoryMenu) {
                RealPlayerSessions.recordViewer(actor, target);
            }
        }
    }
}
