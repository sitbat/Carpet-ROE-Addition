package dev.roe.carpet.addition.mixin;

import java.util.List;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.npc.CatSpawner;
import net.minecraft.world.level.CustomSpawner;
import net.minecraft.world.level.levelgen.PatrolSpawner;
import net.minecraft.world.level.levelgen.PhantomSpawner;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin({PhantomSpawner.class, PatrolSpawner.class, CatSpawner.class})
public interface CheckpointSpawnerAccess {
    @Accessor("nextTick")
    int roe$spawnerNextTick();

    @Accessor("nextTick")
    void roe$setSpawnerNextTick(int nextTick);

    @Mixin(ServerLevel.class)
    interface LevelAccess {
        @Accessor("customSpawners")
        List<CustomSpawner> roe$customSpawners();
    }
}
