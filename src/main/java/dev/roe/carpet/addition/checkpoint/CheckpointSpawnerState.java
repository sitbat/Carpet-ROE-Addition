package dev.roe.carpet.addition.checkpoint;

import dev.roe.carpet.addition.mixin.CheckpointSpawnerAccess;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.npc.CatSpawner;
import net.minecraft.world.level.CustomSpawner;
import net.minecraft.world.level.levelgen.PatrolSpawner;
import net.minecraft.world.level.levelgen.PhantomSpawner;

final class CheckpointSpawnerState {
    private CheckpointSpawnerState() {}

    static CompoundTag capture(ServerLevel level, Runnable check) {
        CompoundTag snapshot = new CompoundTag();
        spawners(level, check).forEach((name, spawner) -> snapshot.putInt(name, spawner.roe$spawnerNextTick()));
        return snapshot;
    }

    static Runnable prepare(ServerLevel level, Optional<CompoundTag> saved) {
        if (saved.isEmpty()) {
            // Checkpoints created before the counters were saved retain the native startup values.
            return () -> {};
        }
        CompoundTag snapshot = saved.orElseThrow();
        var spawners = spawners(level, () -> {});
        if (snapshot.size() != spawners.size()) {
            throw new IllegalStateException("Checkpoint spawners do not match " + level.dimension().identifier());
        }
        List<Runnable> restores = new ArrayList<>(spawners.size());
        spawners.forEach((name, spawner) -> {
            int nextTick = snapshot.getInt(name).orElseThrow(() ->
                    new IllegalStateException("Missing checkpoint spawner counter for " + name));
            restores.add(() -> spawner.roe$setSpawnerNextTick(nextTick));
        });
        return () -> restores.forEach(Runnable::run);
    }

    private static Map<String, CheckpointSpawnerAccess> spawners(ServerLevel level, Runnable check) {
        Map<String, CheckpointSpawnerAccess> spawners = new LinkedHashMap<>();
        for (CustomSpawner spawner : ((CheckpointSpawnerAccess.LevelAccess) level).roe$customSpawners()) {
            check.run();
            String name = switch (spawner) {
                case PhantomSpawner ignored -> "phantom";
                case PatrolSpawner ignored -> "patrol";
                case CatSpawner ignored -> "cat";
                default -> null;
            };
            if (name != null && spawners.putIfAbsent(name, (CheckpointSpawnerAccess) spawner) != null) {
                throw new IllegalStateException("Duplicate checkpoint spawner " + name + " in " + level.dimension().identifier());
            }
        }
        return spawners;
    }
}
