package dev.roe.carpet.addition.checkpoint;

import dev.roe.carpet.addition.mixin.CheckpointBlockEventsAccess;
import dev.roe.carpet.addition.mixin.CheckpointPistonAccess;
import dev.roe.carpet.addition.mixin.CheckpointRandomAccess;
import dev.roe.carpet.addition.mixin.CheckpointTicketAccess;
import dev.roe.carpet.addition.mixin.CheckpointTickersAccess;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.LongArrayTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.Ticket;
import net.minecraft.server.level.TicketType;
import net.minecraft.util.RandomSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.PrimedTnt;
import net.minecraft.world.entity.vehicle.minecart.AbstractMinecart;
import net.minecraft.world.level.BlockEventData;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.TicketStorage;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.TickingBlockEntity;
import net.minecraft.world.level.block.piston.PistonMovingBlockEntity;
import net.minecraft.world.level.entity.EntityTickList;
import net.minecraft.world.level.levelgen.MarsagliaPolarGaussian;

public final class CheckpointLevelState {
    private static final int BLOCK_TICKING_LEVEL = 32;
    private static final int ENTITY_TICKING_LEVEL = 31;
    private static TicketType bootstrapTicket;

    private CheckpointLevelState() {}

    public static void setBootstrapTicket(TicketType type) {
        bootstrapTicket = type;
    }

    static ListTag capture(MinecraftServer server) {
        ListTag levels = new ListTag();
        for (ServerLevel level : server.getAllLevels()) {
            CompoundTag state = new CompoundTag();
            state.putString("dimension", level.dimension().identifier().toString());
            state.putLong("time", level.getGameTime());
            state.put("events", captureEvents(level));
            Set<BlockPos> tickerPositions = activeTickerPositions(level);
            state.put("pistons", capturePistons(level, tickerPositions));
            state.putLongArray("block_entity_order", tickerPositions.stream().mapToLong(BlockPos::asLong).toArray());
            state.put("entity_order", captureEntityOrder(level));
            state.put("random", captureRandom(level));
            state.put("spawners", CheckpointSpawnerState.capture(level));
            state.put("scheduled_ticks", CheckpointScheduledTicks.capture(level));
            state.put("tickets", captureTickets(level));
            levels.add(state);
        }
        return levels;
    }

    private static ListTag captureEvents(ServerLevel level) {
        ListTag saved = new ListTag();
        for (BlockEventData event : ((CheckpointBlockEventsAccess) level).roe$blockEvents()) {
            CompoundTag entry = new CompoundTag();
            entry.putLong("position", event.pos().asLong());
            entry.putString("block", BuiltInRegistries.BLOCK.getKey(event.block()).toString());
            entry.putInt("a", event.paramA());
            entry.putInt("b", event.paramB());
            saved.add(entry);
        }
        return saved;
    }

    private static Set<BlockPos> activeTickerPositions(ServerLevel level) {
        CheckpointTickersAccess access = (CheckpointTickersAccess) level;
        Set<BlockPos> positions = new LinkedHashSet<>();
        for (List<TickingBlockEntity> list : List.of(access.roe$blockEntityTickers(), access.roe$pendingBlockEntityTickers())) {
            for (TickingBlockEntity ticker : list) {
                if (!ticker.isRemoved()) {
                    BlockPos pos = ticker.getPos();
                    if (pos != null && level.shouldTickBlocksAt(ChunkPos.pack(pos))) {
                        positions.add(pos.immutable());
                    }
                }
            }
        }
        return positions;
    }

    private static ListTag capturePistons(ServerLevel level, Set<BlockPos> positions) {
        ListTag saved = new ListTag();
        for (BlockPos pos : positions) {
            if (level.getBlockEntity(pos) instanceof PistonMovingBlockEntity piston) {
                CheckpointPistonAccess fields = (CheckpointPistonAccess) piston;
                CompoundTag entry = new CompoundTag();
                entry.putLong("position", pos.asLong());
                entry.putString("state", piston.getMovedState().toString());
                entry.putFloat("progress", fields.roe$progress());
                entry.putFloat("previous", fields.roe$previousProgress());
                entry.putLong("last_ticked", piston.getLastTicked());
                entry.putInt("death_ticks", fields.roe$deathTicks());
                saved.add(entry);
            }
        }
        return saved;
    }

    private static ListTag captureEntityOrder(ServerLevel level) {
        ListTag saved = new ListTag();
        ((CheckpointBlockEventsAccess) level).roe$entityTickList().forEach(entity -> {
            UUID uuid = entity.getUUID();
            boolean required = entity instanceof PrimedTnt || entity instanceof AbstractMinecart;
            saved.add(new LongArrayTag(new long[]{uuid.getMostSignificantBits(), uuid.getLeastSignificantBits(), required ? 1 : 0}));
        });
        return saved;
    }

    private static CompoundTag captureRandom(ServerLevel level) {
        RandomSource source = level.getRandom();
        CheckpointRandomAccess.Gaussian gaussian = gaussianSource(level, source);
        long seed = source instanceof CheckpointRandomAccess legacy ? legacy.roe$seed().get()
                : ((CheckpointRandomAccess.SingleThreaded) source).roe$singleThreadedSeed();
        CompoundTag saved = new CompoundTag();
        saved.putLong("seed", seed);
        saved.putBoolean("has_gaussian", gaussian != null && gaussian.roe$hasNextGaussian());
        saved.putDouble("gaussian", gaussian == null ? 0 : gaussian.roe$nextGaussian());
        saved.putInt("block_positions", ((CheckpointTickersAccess) level).roe$randomBlockPosition());
        return saved;
    }

    private static CheckpointRandomAccess.Gaussian gaussianSource(ServerLevel level, RandomSource source) {
        if (source instanceof CheckpointRandomAccess legacy) {
            return (CheckpointRandomAccess.Gaussian) legacy.roe$gaussianSource();
        }
        if (source instanceof CheckpointRandomAccess.SingleThreaded singleThreaded) {
            return (CheckpointRandomAccess.Gaussian) singleThreaded.roe$singleThreadedGaussianSource();
        }
        throw new IllegalStateException("Unsupported random source in " + level.dimension().identifier());
    }

    private static ListTag captureTickets(ServerLevel level) {
        Map<ChunkPos, Integer> anchors = new LinkedHashMap<>();
        TicketStorage storage = level.getChunkSource().getDataStorage().get(TicketStorage.TYPE);
        if (storage != null) {
            ((CheckpointTicketAccess) storage).roe$forEachTicket((pos, ticket) -> {
                int strength = ticket.getTicketLevel();
                if (strength >= 0 && strength <= BLOCK_TICKING_LEVEL && ticket.getType().doesSimulate()) {
                    anchors.merge(pos, strength, Math::min);
                }
            });
        }
        ListTag saved = new ListTag();
        anchors.forEach((pos, strength) -> {
            CompoundTag entry = new CompoundTag();
            entry.putLong("chunk", pos.pack());
            entry.putInt("level", strength);
            saved.add(entry);
        });
        return saved;
    }

    static List<DimensionRestore> prepare(MinecraftServer server, ListTag levels) {
        List<DimensionRestore> jobs = new ArrayList<>();
        for (Tag tag : levels) {
            CompoundTag saved = (CompoundTag) tag;
            Identifier dimension = Identifier.tryParse(saved.getStringOr("dimension", ""));
            ServerLevel level = dimension == null ? null : server.getLevel(ResourceKey.create(Registries.DIMENSION, dimension));
            if (level == null || level.getGameTime() != saved.getLongOr("time", Long.MIN_VALUE)) {
                throw new IllegalStateException("Checkpoint time or dimension does not match " + dimension);
            }
            jobs.add(new DimensionRestore(level, saved));
        }
        // Validate every dimension and event before installing any startup ticket.
        for (DimensionRestore job : jobs) {
            job.installTickets();
        }
        return jobs;
    }

    static final class DimensionRestore {
        private final ServerLevel level;
        private final Map<ChunkPos, Integer> anchors = new LinkedHashMap<>();
        private final Map<ChunkPos, Integer> requiredChunks = new LinkedHashMap<>();
        private final List<CompoundTag> pistons = new ArrayList<>();
        private final List<BlockEventData> events = new ArrayList<>();
        private final long[] blockEntityOrder;
        private final Map<UUID, Boolean> entityOrder = new LinkedHashMap<>();
        private final CompoundTag random;
        private final CheckpointScheduledTicks.Restore scheduledTicks;
        private final Runnable restoreSpawners;

        private DimensionRestore(ServerLevel level, CompoundTag saved) {
            this.level = level;
            blockEntityOrder = saved.getLongArray("block_entity_order").orElseThrow();
            for (Tag tag : saved.getList("entity_order").orElseThrow()) {
                long[] entry = ((LongArrayTag) tag).getAsLongArray();
                if (entry.length != 3 || (entry[2] != 0 && entry[2] != 1)) {
                    throw new IllegalStateException("Invalid checkpoint entity order");
                }
                entityOrder.put(new UUID(entry[0], entry[1]), entry[2] == 1);
            }
            random = saved.getCompound("random").orElseThrow();
            restoreSpawners = CheckpointSpawnerState.prepare(level, saved.getCompound("spawners"));
            scheduledTicks = CheckpointScheduledTicks.prepare(level, saved.getCompound("scheduled_ticks").orElseThrow());
            gaussianSource(level, level.getRandom());
            for (Tag tag : saved.getList("tickets").orElseThrow()) {
                CompoundTag entry = (CompoundTag) tag;
                ChunkPos pos = ChunkPos.unpack(entry.getLong("chunk").orElseThrow());
                int strength = entry.getIntOr("level", -1);
                if (strength < 0 || strength > BLOCK_TICKING_LEVEL) {
                    throw new IllegalStateException("Invalid checkpoint ticket at " + pos);
                }
                anchors.put(pos, strength);
                int radius = BLOCK_TICKING_LEVEL - strength;
                for (int dx = -radius; dx <= radius; dx++) {
                    for (int dz = -radius; dz <= radius; dz++) {
                        int chunkLevel = strength + Math.max(Math.abs(dx), Math.abs(dz));
                        requiredChunks.merge(new ChunkPos(pos.x() + dx, pos.z() + dz), chunkLevel, Math::min);
                    }
                }
            }
            for (Tag tag : saved.getList("pistons").orElseThrow()) {
                CompoundTag entry = (CompoundTag) tag;
                pistons.add(entry);
            }
            for (Tag tag : saved.getList("events").orElseThrow()) {
                CompoundTag entry = (CompoundTag) tag;
                Identifier id = Identifier.tryParse(entry.getStringOr("block", ""));
                Block block = id != null && BuiltInRegistries.BLOCK.containsKey(id) ? BuiltInRegistries.BLOCK.getValue(id) : null;
                if (block == null) {
                    throw new IllegalStateException("Unknown checkpoint block event type " + id);
                }
                events.add(new BlockEventData(BlockPos.of(entry.getLong("position").orElseThrow()), block,
                        entry.getInt("a").orElseThrow(), entry.getInt("b").orElseThrow()));
            }
        }

        private void installTickets() {
            anchors.forEach((pos, strength) -> level.getChunkSource().addTicket(new Ticket(bootstrapTicket, strength), pos));
        }

        void removeTickets() {
            TicketStorage storage = level.getChunkSource().getDataStorage().get(TicketStorage.TYPE);
            if (storage != null) {
                anchors.forEach((pos, strength) -> storage.removeTicket(new Ticket(bootstrapTicket, strength), pos));
            }
        }

        void blockers(List<String> missing) {
            scheduledTicks.blockers(missing);
            for (Map.Entry<ChunkPos, Integer> chunk : requiredChunks.entrySet()) {
                ChunkPos pos = chunk.getKey();
                boolean ready = level.getChunkSource().getChunkNow(pos.x(), pos.z()) != null
                        && level.shouldTickBlocksAt(pos.pack());
                if (!ready || (chunk.getValue() <= ENTITY_TICKING_LEVEL && !level.areEntitiesActuallyLoadedAndTicking(pos))) {
                    missing.add(level.dimension().identifier() + " " + pos);
                }
            }
            for (CompoundTag entry : pistons) {
                BlockPos pos = BlockPos.of(entry.getLong("position").orElseThrow());
                ChunkPos chunk = ChunkPos.unpack(ChunkPos.pack(pos));
                if (level.getChunkSource().getChunkNow(chunk.x(), chunk.z()) == null
                        || !(level.getBlockEntity(pos) instanceof PistonMovingBlockEntity piston)
                        || !piston.getMovedState().toString().equals(entry.getStringOr("state", ""))) {
                    missing.add(level.dimension().identifier() + " moving piston " + pos.toShortString());
                }
            }
            Set<UUID> requiredEntities = new LinkedHashSet<>();
            entityOrder.forEach((id, required) -> {
                if (required) {
                    requiredEntities.add(id);
                }
            });
            ((CheckpointBlockEventsAccess) level).roe$entityTickList().forEach(entity -> requiredEntities.remove(entity.getUUID()));
            for (UUID id : requiredEntities) {
                missing.add(level.dimension().identifier() + " ticking entity " + id);
            }
        }

        void restore() {
            for (CompoundTag entry : pistons) {
                BlockPos pos = BlockPos.of(entry.getLong("position").orElseThrow());
                CheckpointPistonAccess piston = (CheckpointPistonAccess) level.getBlockEntity(pos);
                piston.roe$setProgress(entry.getFloat("progress").orElseThrow());
                piston.roe$setPreviousProgress(entry.getFloat("previous").orElseThrow());
                piston.roe$setLastTicked(entry.getLong("last_ticked").orElseThrow());
                piston.roe$setDeathTicks(entry.getInt("death_ticks").orElseThrow());
            }
            var queue = ((CheckpointBlockEventsAccess) level).roe$blockEvents();
            List<BlockEventData> duringLoad = List.copyOf(queue);
            queue.clear();
            queue.addAll(events);
            queue.addAll(duringLoad);
            scheduledTicks.restore();
            restoreBlockEntityOrder();
            restoreEntityOrder();
            restoreSpawners.run();
            restoreRandom();
        }

        private void restoreBlockEntityOrder() {
            CheckpointTickersAccess access = (CheckpointTickersAccess) level;
            List<TickingBlockEntity> active = access.roe$blockEntityTickers();
            List<TickingBlockEntity> pending = access.roe$pendingBlockEntityTickers();
            Map<Long, List<TickingBlockEntity>> byPosition = new LinkedHashMap<>();
            for (List<TickingBlockEntity> tickers : List.of(active, pending)) {
                for (TickingBlockEntity ticker : tickers) {
                    if (!ticker.isRemoved()) {
                        // Sleeping tickers can have no position until they are rebound.
                        BlockPos pos = ticker.getPos();
                        byPosition.computeIfAbsent(pos == null ? null : pos.asLong(), key -> new ArrayList<>()).add(ticker);
                    }
                }
            }
            active.clear();
            pending.clear();
            for (long position : blockEntityOrder) {
                List<TickingBlockEntity> tickers = byPosition.remove(position);
                if (tickers != null) {
                    active.addAll(tickers);
                }
            }
            byPosition.values().forEach(active::addAll);
        }

        private void restoreEntityOrder() {
            EntityTickList tickList = ((CheckpointBlockEventsAccess) level).roe$entityTickList();
            Map<UUID, Entity> loaded = new LinkedHashMap<>();
            tickList.forEach(entity -> loaded.put(entity.getUUID(), entity));
            loaded.values().forEach(tickList::remove);
            for (UUID id : entityOrder.keySet()) {
                Entity entity = loaded.remove(id);
                if (entity != null) {
                    tickList.add(entity);
                }
            }
            loaded.values().forEach(tickList::add);
        }

        private void restoreRandom() {
            RandomSource source = level.getRandom();
            CheckpointRandomAccess.Gaussian gaussian = gaussianSource(level, source);
            long seed = random.getLong("seed").orElseThrow();
            boolean hasGaussian = random.getBoolean("has_gaussian").orElseThrow();
            double nextGaussian = random.getDouble("gaussian").orElseThrow();
            if (source instanceof CheckpointRandomAccess legacy) {
                legacy.roe$seed().set(seed);
            } else {
                CheckpointRandomAccess.SingleThreaded singleThreaded = (CheckpointRandomAccess.SingleThreaded) source;
                singleThreaded.roe$setSingleThreadedSeed(seed);
                if (gaussian == null && hasGaussian) {
                    MarsagliaPolarGaussian cache = new MarsagliaPolarGaussian(source);
                    singleThreaded.roe$setSingleThreadedGaussianSource(cache);
                    gaussian = (CheckpointRandomAccess.Gaussian) cache;
                }
            }
            if (gaussian != null) {
                gaussian.roe$setHasNextGaussian(hasGaussian);
                gaussian.roe$setNextGaussian(nextGaussian);
            }
            ((CheckpointTickersAccess) level).roe$setRandomBlockPosition(random.getInt("block_positions").orElseThrow());
        }
    }
}
