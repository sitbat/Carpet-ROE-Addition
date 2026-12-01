package dev.roe.carpet.addition.checkpoint;

import dev.roe.carpet.addition.mixin.CheckpointScheduledTicksAccess;
import dev.roe.carpet.addition.mixin.CheckpointSubTickAccess;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.FullChunkStatus;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.ticks.LevelChunkTicks;
import net.minecraft.world.ticks.LevelTicks;
import net.minecraft.world.ticks.ScheduledTick;
import net.minecraft.world.ticks.TickPriority;

public final class CheckpointScheduledTicks {
    private CheckpointScheduledTicks() {}

    public static CompoundTag capture(ServerLevel level) {
        var blocks = containers(level.getBlockTicks());
        var fluids = containers(level.getFluidTicks());
        ListTag chunks = new ListTag();
        for (var entry : blocks.long2ObjectEntrySet()) {
            long packed = entry.getLongKey();
            ChunkPos pos = ChunkPos.unpack(packed);
            LevelChunkTicks<Block> blockTicks = entry.getValue();
            LevelChunkTicks<Fluid> fluidTicks = fluids.get(packed);
            if (tickingChunk(level, pos) == null || !unpacked(blockTicks) || !unpacked(fluidTicks)) {
                continue;
            }
            CompoundTag chunk = new CompoundTag();
            chunk.putLong("chunk", packed);
            chunk.put("blocks", captureTicks(blockTicks, BuiltInRegistries.BLOCK));
            chunk.put("fluids", captureTicks(fluidTicks, BuiltInRegistries.FLUID));
            chunks.add(chunk);
        }
        CompoundTag snapshot = new CompoundTag();
        snapshot.putLong("next_order", ((CheckpointSubTickAccess) level).roe$subTickCount());
        snapshot.put("chunks", chunks);
        return snapshot;
    }

    private static <T> ListTag captureTicks(LevelChunkTicks<T> container, Registry<T> registry) {
        ListTag saved = new ListTag();
        container.getAll().forEach(tick -> {
            CompoundTag entry = new CompoundTag();
            entry.putString("type", registry.getKey(tick.type()).toString());
            entry.putLong("position", tick.pos().asLong());
            entry.putLong("trigger", tick.triggerTick());
            entry.putInt("priority", tick.priority().getValue());
            entry.putLong("order", tick.subTickOrder());
            saved.add(entry);
        });
        return saved;
    }

    public static Restore prepare(ServerLevel level, CompoundTag snapshot) {
        long nextOrder = snapshot.getLong("next_order").orElseThrow();
        if (nextOrder < 0) {
            throw new IllegalStateException("Invalid checkpoint scheduled tick counter");
        }
        List<ChunkTicks> chunks = new ArrayList<>();
        Set<ChunkPos> positions = new HashSet<>();
        for (Tag tag : snapshot.getList("chunks").orElseThrow()) {
            CompoundTag chunk = (CompoundTag) tag;
            ChunkPos pos = ChunkPos.unpack(chunk.getLong("chunk").orElseThrow());
            if (!positions.add(pos)) {
                throw new IllegalStateException("Duplicate checkpoint scheduled tick chunk " + pos);
            }
            chunks.add(new ChunkTicks(pos,
                    readTicks(chunk.getList("blocks").orElseThrow(), BuiltInRegistries.BLOCK, pos),
                    readTicks(chunk.getList("fluids").orElseThrow(), BuiltInRegistries.FLUID, pos)));
        }
        return new Restore(level, chunks, nextOrder);
    }

    private static <T> List<ScheduledTick<T>> readTicks(ListTag saved, Registry<T> registry, ChunkPos chunk) {
        List<ScheduledTick<T>> ticks = new ArrayList<>(saved.size());
        Set<ScheduledTick<T>> keys = new HashSet<>();
        for (Tag tag : saved) {
            CompoundTag entry = (CompoundTag) tag;
            Identifier id = Identifier.tryParse(entry.getString("type").orElseThrow());
            if (id == null || !registry.containsKey(id)) {
                throw new IllegalStateException("Unknown checkpoint scheduled tick type " + id);
            }
            T type = registry.getValue(id);
            BlockPos pos = BlockPos.of(entry.getLong("position").orElseThrow());
            int priorityValue = entry.getInt("priority").orElseThrow();
            TickPriority priority = TickPriority.byValue(priorityValue);
            if (ChunkPos.pack(pos) != chunk.pack() || priority.getValue() != priorityValue
                    || !keys.add(ScheduledTick.probe(type, pos))) {
                throw new IllegalStateException("Invalid checkpoint scheduled tick at " + pos.toShortString());
            }
            ticks.add(new ScheduledTick<>(type, pos, entry.getLong("trigger").orElseThrow(), priority,
                    entry.getLong("order").orElseThrow()));
        }
        return ticks;
    }

    public static final class Restore {
        private final ServerLevel level;
        private final List<ChunkTicks> chunks;
        private final long nextOrder;

        private Restore(ServerLevel level, List<ChunkTicks> chunks, long nextOrder) {
            this.level = level;
            this.chunks = chunks;
            this.nextOrder = nextOrder;
        }

        public void blockers(List<String> missing) {
            var blocks = containers(level.getBlockTicks());
            var fluids = containers(level.getFluidTicks());
            for (ChunkTicks chunk : chunks) {
                long packed = chunk.pos().pack();
                if (tickingChunk(level, chunk.pos()) == null || !unpacked(blocks.get(packed)) || !unpacked(fluids.get(packed))) {
                    missing.add(level.dimension().identifier() + " scheduled ticks " + chunk.pos());
                }
            }
        }

        public void restore() {
            for (ChunkTicks saved : chunks) {
                ChunkPos pos = saved.pos();
                LevelChunk chunk = tickingChunk(level, pos);
                if (chunk == null) {
                    throw new IllegalStateException("Checkpoint scheduled tick chunk is unavailable at " + pos);
                }
                boolean changed = replace(level.getBlockTicks(), pos, saved.blocks());
                changed |= replace(level.getFluidTicks(), pos, saved.fluids());
                if (changed) {
                    chunk.markUnsaved();
                }
            }
            CheckpointSubTickAccess orders = (CheckpointSubTickAccess) level;
            orders.roe$setSubTickCount(Math.max(nextOrder, orders.roe$subTickCount()));
        }
    }

    private static <T> boolean replace(LevelTicks<T> scheduler, ChunkPos pos, List<ScheduledTick<T>> saved) {
        LevelChunkTicks<T> container = containers(scheduler).get(pos.pack());
        if (!unpacked(container)) {
            throw new IllegalStateException("Checkpoint scheduled ticks have not loaded at " + pos);
        }
        if (container.count() == saved.size() && container.getAll().allMatch(new HashSet<>(saved)::contains)) {
            return false;
        }
        // Repair the native queue, its uniqueness index, and the scheduler's next-trigger cache together.
        scheduler.removeContainer(pos);
        container.removeIf(tick -> true);
        saved.forEach(container::schedule);
        scheduler.addContainer(pos, container);
        return true;
    }

    private static boolean unpacked(LevelChunkTicks<?> container) {
        return container != null && container.count() == container.getAll().count();
    }

    private static LevelChunk tickingChunk(ServerLevel level, ChunkPos pos) {
        if (!level.shouldTickBlocksAt(pos.pack())) {
            return null;
        }
        LevelChunk chunk = level.getChunkSource().getChunkNow(pos.x(), pos.z());
        return chunk != null && chunk.getFullStatus().isOrAfter(FullChunkStatus.BLOCK_TICKING) ? chunk : null;
    }

    @SuppressWarnings("unchecked")
    private static <T> Long2ObjectMap<LevelChunkTicks<T>> containers(LevelTicks<T> scheduler) {
        return ((CheckpointScheduledTicksAccess<T>) (Object) scheduler).roe$scheduledTickContainers();
    }

    private record ChunkTicks(ChunkPos pos, List<ScheduledTick<Block>> blocks, List<ScheduledTick<Fluid>> fluids) {}
}
