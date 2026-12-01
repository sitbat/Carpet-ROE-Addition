package dev.roe.carpet.addition.mixin;

import java.util.Map;
import net.minecraft.resources.Identifier;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.ItemCooldowns;
import net.minecraft.world.item.ItemStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;

@Mixin(ItemCooldowns.class)
public interface CheckpointItemStateAccess {
    @Accessor("cooldowns")
    Map<Identifier, Object> roe$cooldowns();

    @Accessor("tickCount")
    int roe$cooldownTick();

    @Accessor("tickCount")
    void roe$setCooldownTick(int tick);

    @Mixin(targets = "net.minecraft.world.item.ItemCooldowns$CooldownInstance")
    interface Cooldown {
        @Accessor("startTime") int roe$startTime();

        @Accessor("endTime") int roe$endTime();
    }

    @Mixin(LivingEntity.class)
    interface Use {
        @Accessor("useItem") void roe$setUseItem(ItemStack stack);

        @Accessor("useItemRemaining") void roe$setUseItemRemaining(int ticks);

        @Invoker("setLivingEntityFlag") void roe$setLivingEntityFlag(int flag, boolean enabled);
    }
}
