package dev.roe.carpet.addition.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.roe.carpet.addition.villager.VillagerTradeOnly;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.Brain;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.entity.npc.villager.VillagerProfession;
import net.minecraft.world.entity.schedule.Activity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Villager.class)
abstract class VillagerTradeOnlyMixin {
    @Unique private static final int roe$RESTOCK_INTERVAL = 20;
    @Unique private Brain<LivingEntity> roe$stoppedBrain;
    @Unique private long roe$nextRestockCheck = Long.MIN_VALUE;
    @Unique private boolean roe$skippedBrainThisTick;

    @Inject(method = "tick", at = @At("HEAD"))
    private void roe$beginTradeOnlyTick(CallbackInfo ci) {
        roe$skippedBrainThisTick = false;
    }

    @WrapOperation(method = "customServerAiStep", at = @At(value = "INVOKE", target =
            "Lnet/minecraft/world/entity/ai/Brain;tick(Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/entity/LivingEntity;)V"))
    private void roe$skipUnneededBrainWork(Brain<LivingEntity> brain, ServerLevel level, LivingEntity entity,
                                          Operation<Void> original) {
        Villager villager = (Villager) entity;
        // Let a sleeping villager finish naturally. Waking can move it off the bed.
        if (!roe$isTradeOnly(level, villager) || villager.isSleeping()) {
            roe$releaseTradeOnly();
            original.call(brain, level, entity);
            return;
        }
        // Let vanilla stop running behaviors once, including navigation.
        if (brain != roe$stoppedBrain) {
            brain.stopAll(level, entity);
            roe$stoppedBrain = brain;
        }
        roe$skippedBrainThisTick = true;
    }

    @Inject(method = "tick", at = @At("TAIL"))
    private void roe$restockTradeOnlyVillager(CallbackInfo ci) {
        Villager villager = (Villager) (Object) this;
        if (!roe$skippedBrainThisTick || !(villager.level() instanceof ServerLevel level)) {
            return;
        }
        if (!roe$isTradeOnly(level, villager)) {
            roe$releaseTradeOnly();
            return;
        }
        if (!villager.isAlive() || villager.isBaby()) {
            return;
        }
        var profession = villager.getVillagerData().profession();
        if (profession.is(VillagerProfession.NONE) || profession.is(VillagerProfession.NITWIT)) {
            return;
        }
        long time = level.getGameTime();
        if (time < roe$nextRestockCheck) {
            return;
        }
        roe$nextRestockCheck = time + roe$RESTOCK_INTERVAL;
        var brain = villager.getBrain();
        brain.updateActivityFromSchedule(level.environmentAttributes(), time, villager.position());
        if (brain.isActive(Activity.WORK) && villager.canRestock() && villager.shouldRestock(level)) {
            villager.restock();
        }
    }

    @Unique
    private static boolean roe$isTradeOnly(ServerLevel level, Villager villager) {
        return VillagerTradeOnly.enabled(level.getServer())
                && VillagerTradeOnly.matches(level.getServer(), level.getBlockState(villager.blockPosition().below()).getBlock());
    }

    @Unique
    private void roe$releaseTradeOnly() {
        roe$stoppedBrain = null;
        roe$nextRestockCheck = Long.MIN_VALUE;
    }
}
