package dev.roe.carpet.addition.checkpoint;

import dev.roe.carpet.addition.mixin.CheckpointScheduledTicksAccess;
import dev.roe.carpet.addition.mixin.CheckpointSubTickAccess;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Registry;
import net.minecraft.core.SectionPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.LongTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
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
import org.jspecify.annotations.Nullable;

public final class CheckpointScheduledTicks {
    private static final int BYTES_PER_PACKED_TICK = 3 * Long.BYTES + Integer.BYTES + Byte.BYTES;
    private static final long PACKED_Y_MASK = (1L << BlockPos.PACKED_Y_LENGTH) - 1;

    private CheckpointScheduledTicks() {}

    public static CompoundTag capture(ServerLevel level, CaptureBudget budget) {
        return capture(level, budget, () -> {});
    }

    static CompoundTag capture(ServerLevel level, CaptureBudget budget, Runnable check) {
        check.run();
        ListTag chunks = new ListTag();
        forEachCapturedChunk(level, check, (packed, blockTicks, fluidTicks) -> {
            budget.accountRows(blockTicks.count() + (long) fluidTicks.count());
            CompoundTag chunk = new CompoundTag();
            chunk.putLong("chunk", packed);
            chunk.put("blocks", captureTicks(blockTicks, BuiltInRegistries.BLOCK, check));
            chunk.put("fluids", captureTicks(fluidTicks, BuiltInRegistries.FLUID, check));
            chunks.add(chunk);
        });
        check.run();
        CompoundTag snapshot = new CompoundTag();
        snapshot.putLong("next_order", ((CheckpointSubTickAccess) level).roe$subTickCount());
        snapshot.put("chunks", chunks);
        return snapshot;
    }

    static Estimate estimate(MinecraftServer server) {
        Estimate estimate = new Estimate();
        Runnable check = () -> {};
        for (ServerLevel level : server.getAllLevels()) {
            forEachCapturedChunk(level, check, estimate::account);
        }
        return estimate;
    }

    private static void forEachCapturedChunk(ServerLevel level, Runnable check, ChunkQueuesConsumer consumer) {
        var blocks = containers(level.getBlockTicks());
        var fluids = containers(level.getFluidTicks());
        int visited = 0;
        for (var entry : blocks.long2ObjectEntrySet()) {
            if ((visited++ & 63) == 0) {
                check.run();
            }
            long packed = entry.getLongKey();
            ChunkPos pos = ChunkPos.unpack(packed);
            LevelChunkTicks<Block> blockTicks = entry.getValue();
            LevelChunkTicks<Fluid> fluidTicks = fluids.get(packed);
            if (tickingChunk(level, pos) == null || !unpacked(blockTicks) || !unpacked(fluidTicks)) {
                continue;
            }
            consumer.accept(packed, blockTicks, fluidTicks);
        }
    }

    @FunctionalInterface
    private interface ChunkQueuesConsumer {
        void accept(long chunk, LevelChunkTicks<Block> blocks, LevelChunkTicks<Fluid> fluids);
    }

    private static <T> CompoundTag captureTicks(LevelChunkTicks<T> container, Registry<T> registry, Runnable check) {
        check.run();
        int count = container.count();
        ListTag types = new ListTag();
        long[] positions = new long[count];
        long[] triggers = new long[count];
        long[] orders = new long[count];
        int[] typeIndices = new int[count];
        byte[] priorities = new byte[count];
        if (count != 0) {
            var indices = new Object2IntOpenHashMap<T>();
            indices.defaultReturnValue(-1);
            // Keep native queue encounter order, including ticks with equal comparator keys.
            var ticks = container.getAll().iterator();
            for (int row = 0; ticks.hasNext(); row++) {
                if ((row & 63) == 0) {
                    check.run();
                }
                ScheduledTick<T> tick = ticks.next();
                T type = tick.type();
                int typeIndex = indices.getInt(type);
                if (typeIndex < 0) {
                    typeIndex = types.size();
                    types.add(StringTag.valueOf(registry.getKey(type).toString()));
                    indices.put(type, typeIndex);
                }
                typeIndices[row] = typeIndex;
                positions[row] = tick.pos().asLong();
                triggers[row] = tick.triggerTick();
                priorities[row] = (byte) tick.priority().getValue();
                orders[row] = tick.subTickOrder();
            }
        }
        CompoundTag saved = new CompoundTag();
        saved.put("types", types);
        saved.putLongArray("positions", positions);
        saved.putLongArray("triggers", triggers);
        saved.putLongArray("orders", orders);
        saved.putIntArray("type_indices", typeIndices);
        saved.putByteArray("priorities", priorities);
        return saved;
    }

    public static Restore prepare(ServerLevel level, CompoundTag snapshot, boolean legacy) {
        List<ChunkTicks> chunks = new ArrayList<>();
        long nextOrder = decode(snapshot, legacy, chunks);
        return new Restore(level, chunks, nextOrder);
    }

    public static void validate(CompoundTag snapshot, boolean legacy) {
        decode(snapshot, legacy, null);
    }

    private static long decode(CompoundTag snapshot, boolean legacy, @Nullable List<ChunkTicks> chunks) {
        long nextOrder = requireLong(snapshot, "next_order");
        if (nextOrder < 0) {
            throw new IllegalStateException("Invalid checkpoint scheduled tick counter");
        }
        var positions = new LongOpenHashSet();
        for (Tag tag : snapshot.getList("chunks").orElseThrow(() -> invalidField("chunks"))) {
            if (!(tag instanceof CompoundTag chunk)) {
                throw invalidField("chunks");
            }
            long chunkKey = requireLong(chunk, "chunk");
            ChunkPos pos = ChunkPos.unpack(chunkKey);
            if (!positions.add(chunkKey)) {
                throw new IllegalStateException("Duplicate checkpoint scheduled tick chunk " + pos);
            }
            boolean restore = chunks != null;
            List<ScheduledTick<Block>> blocks;
            List<ScheduledTick<Fluid>> fluids;
            if (legacy) {
                blocks = readLegacyTicks(chunk.getList("blocks").orElseThrow(() -> invalidField("blocks")),
                        BuiltInRegistries.BLOCK, pos, restore);
                fluids = readLegacyTicks(chunk.getList("fluids").orElseThrow(() -> invalidField("fluids")),
                        BuiltInRegistries.FLUID, pos, restore);
            } else {
                blocks = readPackedTicks(chunk.getCompound("blocks").orElseThrow(() -> invalidField("blocks")),
                        BuiltInRegistries.BLOCK, pos, restore);
                fluids = readPackedTicks(chunk.getCompound("fluids").orElseThrow(() -> invalidField("fluids")),
                        BuiltInRegistries.FLUID, pos, restore);
            }
            if (chunks != null) {
                chunks.add(new ChunkTicks(pos, blocks, fluids));
            }
        }
        return nextOrder;
    }

    private static <T> List<ScheduledTick<T>> readPackedTicks(CompoundTag saved, Registry<T> registry, ChunkPos chunk,
                                                             boolean restore) {
        long[] positions = saved.getLongArray("positions").orElseThrow(() -> invalidField("positions"));
        long[] triggers = saved.getLongArray("triggers").orElseThrow(() -> invalidField("triggers"));
        long[] orders = saved.getLongArray("orders").orElseThrow(() -> invalidField("orders"));
        int[] typeIndices = saved.getIntArray("type_indices").orElseThrow(() -> invalidField("type_indices"));
        byte[] priorities = saved.getByteArray("priorities").orElseThrow(() -> invalidField("priorities"));
        ListTag typeTable = saved.getList("types").orElseThrow(() -> invalidField("types"));
        int count = positions.length;
        if (triggers.length != count || orders.length != count || typeIndices.length != count
                || priorities.length != count) {
            throw new IllegalStateException("Mismatched checkpoint scheduled tick columns in chunk " + chunk);
        }
        if (typeTable.size() > Math.min(count, registry.size()) || (count != 0 && typeTable.isEmpty())) {
            throw invalidField("types");
        }
        if (count == 0) {
            return List.of();
        }
        List<T> types = new ArrayList<>(typeTable.size());
        Set<T> distinctTypes = new HashSet<>();
        for (Tag tag : typeTable) {
            if (!(tag instanceof StringTag entry)) {
                throw invalidField("types");
            }
            T type = resolveType(registry, entry.value());
            if (!distinctTypes.add(type)) {
                throw new IllegalStateException("Duplicate checkpoint scheduled tick type " + entry.value());
            }
            types.add(type);
        }
        var keys = new LongOpenHashSet(count);
        List<ScheduledTick<T>> ticks = restore ? new ArrayList<>(count) : List.of();
        for (int row = 0; row < count; row++) {
            int typeIndex = typeIndices[row];
            if (typeIndex < 0 || typeIndex >= types.size()) {
                throw new IllegalStateException("Invalid checkpoint scheduled tick type index " + typeIndex
                        + " in chunk " + chunk);
            }
            long position = positions[row];
            TickPriority priority = validateTick(chunk, keys, position, priorities[row], typeIndex);
            if (restore) {
                ticks.add(new ScheduledTick<>(types.get(typeIndex), BlockPos.of(position), triggers[row], priority, orders[row]));
            }
        }
        return ticks;
    }

    private static <T> List<ScheduledTick<T>> readLegacyTicks(ListTag saved, Registry<T> registry, ChunkPos chunk,
                                                             boolean restore) {
        if (saved.isEmpty()) {
            return List.of();
        }
        var keys = new LongOpenHashSet(saved.size());
        List<ScheduledTick<T>> ticks = restore ? new ArrayList<>(saved.size()) : List.of();
        for (Tag tag : saved) {
            if (!(tag instanceof CompoundTag entry)) {
                throw invalidField("legacy tick entry");
            }
            T type = resolveType(registry, entry.getString("type").orElseThrow(() -> invalidField("type")));
            long position = requireLong(entry, "position");
            long trigger = requireLong(entry, "trigger");
            long order = requireLong(entry, "order");
            if (!(entry.get("priority") instanceof IntTag priorityValue)) {
                throw invalidField("priority");
            }
            TickPriority priority = validateTick(chunk, keys, position, priorityValue.value(), registry.getId(type));
            if (restore) {
                ticks.add(new ScheduledTick<>(type, BlockPos.of(position), trigger, priority, order));
            }
        }
        return ticks;
    }

    private static TickPriority validateTick(ChunkPos chunk, LongOpenHashSet keys, long position, int priorityValue, int typeIndex) {
        int x = BlockPos.getX(position);
        int z = BlockPos.getZ(position);
        // A (local position, type) pair is the native queue's uniqueness key.
        int localColumn = SectionPos.sectionRelative(x) | (SectionPos.sectionRelative(z) << SectionPos.SECTION_BITS);
        long y = BlockPos.getY(position) & PACKED_Y_MASK;
        long typeAndY = ((long) typeIndex << BlockPos.PACKED_Y_LENGTH) | y;
        long key = (typeAndY << (2 * SectionPos.SECTION_BITS)) | localColumn;
        TickPriority priority = TickPriority.byValue(priorityValue);
        if (SectionPos.blockToSectionCoord(x) != chunk.x() || SectionPos.blockToSectionCoord(z) != chunk.z()
                || priority.getValue() != priorityValue || !keys.add(key)) {
            throw new IllegalStateException("Invalid or duplicate checkpoint scheduled tick at "
                    + BlockPos.of(position).toShortString());
        }
        return priority;
    }

    private static <T> T resolveType(Registry<T> registry, String name) {
        Identifier id = Identifier.tryParse(name);
        if (id == null || !registry.containsKey(id)) {
            throw new IllegalStateException("Unknown checkpoint scheduled tick type " + name);
        }
        return registry.getValue(id);
    }

    private static long requireLong(CompoundTag tag, String field) {
        if (!(tag.get(field) instanceof LongTag value)) {
            throw invalidField(field);
        }
        return value.value();
    }

    private static IllegalStateException invalidField(String field) {
        return new IllegalStateException("Invalid checkpoint scheduled tick field " + field);
    }

    static final class Estimate {
        private long blocks;
        private long fluids;

        private void account(long packed, LevelChunkTicks<Block> blockTicks, LevelChunkTicks<Fluid> fluidTicks) {
            blocks += blockTicks.count();
            fluids += fluidTicks.count();
        }

        long blocks() {
            return blocks;
        }

        long fluids() {
            return fluids;
        }

        long minimumBytes() {
            return packedRowBytes(blocks + fluids);
        }
    }

    private static long packedRowBytes(long rows) {
        return rows * BYTES_PER_PACKED_TICK;
    }

    static final class CaptureBudget {
        private long remainingBytes;

        CaptureBudget(long nbtBudget) {
            this.remainingBytes = nbtBudget;
        }

        private void accountRows(long rows) {
            // Fail before allocating columns if the rows alone would exceed the read budget.
            remainingBytes -= packedRowBytes(rows);
            if (remainingBytes < 0) {
                throw new CheckpointBlocker("Scheduled ticks exceed the restart checkpoint read budget",
                        "待执行更新已超出检查点容量。等部分更新执行后，先运行 /checkpointRestart check。");
            }
        }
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

        void blockers(List<CheckpointWait> missing) {
            var blocks = containers(level.getBlockTicks());
            var fluids = containers(level.getFluidTicks());
            String dimension = level.dimension().identifier().toString();
            for (ChunkTicks chunk : chunks) {
                long packed = chunk.pos().pack();
                if (tickingChunk(level, chunk.pos()) == null || !unpacked(blocks.get(packed)) || !unpacked(fluids.get(packed))) {
                    missing.add(new CheckpointWait(dimension + " scheduled ticks " + chunk.pos(),
                            "维度 " + dimension + " 的区块 " + chunk.pos() + " 尚未加载待执行更新。"));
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
