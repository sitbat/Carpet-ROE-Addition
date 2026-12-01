package dev.roe.carpet.addition.mixin;

import it.unimi.dsi.fastutil.objects.ObjectLinkedOpenHashSet;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.BlockEventData;
import net.minecraft.world.level.entity.EntityTickList;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(ServerLevel.class)
public interface CheckpointBlockEventsAccess {
    @Accessor("blockEvents")
    ObjectLinkedOpenHashSet<BlockEventData> roe$blockEvents();

    @Accessor("entityTickList")
    EntityTickList roe$entityTickList();
}
