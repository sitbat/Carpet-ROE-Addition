package dev.roe.carpet.addition.verify;

import com.mojang.logging.LogUtils;
import dev.roe.carpet.addition.verify.mixin.LevelTickerAccessor;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.item.PrimedTnt;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.TickingBlockEntity;
import net.minecraft.world.level.block.piston.PistonBaseBlock;
import net.minecraft.world.level.block.piston.PistonMovingBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.redstone.Orientation;
import net.minecraft.world.phys.AABB;

public final class ServerVerification {
    private static final String PREFIX = "carpet.roe.verify.";
    private static final String SCENARIO = System.getProperty(PREFIX + "scenario", "");
    private static final boolean DUPLICATION = SCENARIO.equals("dupe");
    private static final boolean RESUME = SCENARIO.equals("resume");
    private static final boolean TRACE = DUPLICATION || SCENARIO.equals("trace") || RESUME;
    private static final boolean SWITCH = Boolean.getBoolean(PREFIX + "switch");
    private static final boolean CHECKPOINT = Boolean.getBoolean(PREFIX + "checkpoint");
    private static final int WARMUP = Integer.getInteger(PREFIX + "warmup", RESUME ? 0 : 100);
    private static final int TICKS = Integer.getInteger(PREFIX + "ticks", 220);
    private static final int EXPIRED_COUNT = Integer.getInteger(PREFIX + "expired", 8_192);
    private static final int RESIDENT_COUNT = Integer.getInteger(PREFIX + "resident", 4_096);
    private static final int CHUNK_X = 8;
    private static final int CHUNK_Z = 8;
    private static final int X = CHUNK_X * 16;
    private static final int Z = CHUNK_Z * 16;
    private static final List<String> ticks = new ArrayList<>();
    private static final List<String> events = new ArrayList<>();
    private static final List<ProbeTicker> expired = new ArrayList<>();
    private static ServerLevel level;
    private static int floor;
    private static int tick;
    private static long beganNanos;
    private static long beganMillis;
    private static int residentTicks;
    private static int tntSpawned;
    private static int tntExploded;
    private static boolean finished;
    private static boolean recording;
    private static boolean scenarioReady;
    private static ListSnapshot activeAtSwitch;
    private static ListSnapshot pendingAtSwitch;
    private static boolean expectedMode;

    private ServerVerification() {}

    public static void begin(MinecraftServer server) {
        if (SCENARIO.isEmpty() || finished) {
            return;
        }
        beganNanos = 0;
        if (level == null) {
            initializeLevel(server);
        }
        if (!scenarioReady) {
            if ((DUPLICATION || RESUME) && !level.areEntitiesActuallyLoadedAndTicking(new ChunkPos(CHUNK_X, CHUNK_Z))) {
                return;
            }
            if (RESUME) {
                if (nearbyTnt().isEmpty()) {
                    throw new IllegalStateException("Checkpoint TNT is missing from the loaded fixture chunk");
                }
                if (!(level.getBlockEntity(pos(3, 1, 2)) instanceof PistonMovingBlockEntity)) {
                    throw new IllegalStateException("Checkpoint B36 is missing from the loaded fixture chunk");
                }
                server.tickRateManager().setFrozen(false);
            }
            prepareScenario();
            scenarioReady = true;
        }
        int step = tick - WARMUP;
        if (step == 0) {
            LogUtils.getLogger().info("ROE verification start: {} at {}", SCENARIO, System.currentTimeMillis());
        }
        residentTicks = 0;
        recording = TRACE && step >= 0;
        beganMillis = System.currentTimeMillis();
        beganNanos = System.nanoTime();
        if (TRACE) {
            if (recording && !RESUME) {
                expired.forEach(level::addBlockEntityTicker);
                if (DUPLICATION) {
                    duplicationInput(server, step);
                } else {
                    traceInput(server, step);
                }
            }
        } else {
            expired.forEach(level::addBlockEntityTicker);
        }
    }

    public static void end(MinecraftServer server) {
        if (beganNanos == 0 || finished) {
            return;
        }
        long elapsed = System.nanoTime() - beganNanos;
        int step = tick++ - WARMUP;
        if (step < 0) {
            return;
        }
        if (!TRACE && residentTicks != RESIDENT_COUNT) {
            throw new IllegalStateException("Expected " + RESIDENT_COUNT + " resident callbacks, observed " + residentTicks);
        }
        ticks.add(step + "\t" + beganMillis + "\t" + elapsed + "\t" + residentTicks
                + "\t" + (TRACE ? snapshot() : ""));
        recording = false;
        if (step + 1 == TICKS) {
            writeResults();
            if (DUPLICATION && (tntSpawned != 2 || tntExploded != 2 || !TntDupeFixture.retainedTnt(level, dupeOrigin()))) {
                throw new IllegalStateException("Expected two duplicated and exploded TNT entities and a retained source block. Spawns: "
                        + tntSpawned + ", explosions: " + tntExploded + ", source retained: "
                        + TntDupeFixture.retainedTnt(level, dupeOrigin()));
            }
            if (CHECKPOINT) {
                command(server, "tick freeze");
            }
            finished = true;
            LogUtils.getLogger().info("ROE verification complete: {} with {} ticks at {}", SCENARIO, TICKS,
                    System.currentTimeMillis());
        }
    }

    public static void beforeWorlds() {
        if (activeAtSwitch == null) {
            return;
        }
        LevelTickerAccessor tickers = (LevelTickerAccessor) level;
        activeAtSwitch.verify(tickers.roeVerification$activeTickers());
        pendingAtSwitch.verify(tickers.roeVerification$pendingTickers());
        try {
            Class<?> mod = Class.forName("dev.roe.carpet.addition.CarpetRoeAddition");
            boolean actual = (Boolean) mod.getMethod("fastRemovalEnabled").invoke(null);
            if (actual != expectedMode) {
                throw new IllegalStateException("Expected effective ticker rule " + expectedMode + ", observed " + actual);
            }
        } catch (ReflectiveOperationException exception) {
            throw new IllegalStateException("Could not read effective ticker rule", exception);
        }
        LogUtils.getLogger().info("ROE verification hot switch preserved lists and iterators: {} (active={}, pending={})",
                expectedMode, activeAtSwitch.entries.length, pendingAtSwitch.entries.length);
        activeAtSwitch = null;
        pendingAtSwitch = null;
    }

    private static void initializeLevel(MinecraftServer server) {
        level = server.overworld();
        floor = level.getMinY() + 12;
        if (RESUME) {
            // Keep the checkpoint in place until both block and entity simulation are ready.
            server.tickRateManager().setFrozen(true);
        }
        level.setChunkForced(CHUNK_X, CHUNK_Z, true);
        level.getChunk(CHUNK_X, CHUNK_Z);
        LevelTickerAccessor tickers = (LevelTickerAccessor) level;
        LogUtils.getLogger().info("ROE verification active ticker list: {}",
                tickers.roeVerification$activeTickers().getClass().getName());
    }

    private static void prepareScenario() {
        switch (SCENARIO) {
            case "trace" -> {
                prepareFixture();
                prepareTraceTickers();
            }
            case "dupe" -> {
                TntDupeFixture.prepare(level, dupeOrigin());
                prepareTraceTickers();
            }
            case "resume" -> { }
            case "deletion" -> {
                prepareExpired(EXPIRED_COUNT);
                prepareResidents();
            }
            case "normal" -> prepareResidents();
            default -> throw new IllegalArgumentException("Unknown verification scenario: " + SCENARIO);
        }
    }

    private static void prepareResidents() {
        BlockPos position = pos(2, 1, 2);
        for (int i = 0; i < RESIDENT_COUNT; i++) {
            level.addBlockEntityTicker(new ProbeTicker(position, false));
        }
    }

    private static void prepareExpired(int count) {
        BlockPos position = pos(2, 1, 2);
        for (int i = 0; i < count; i++) {
            expired.add(new ProbeTicker(position, true));
        }
    }

    private static void prepareTraceTickers() {
        prepareExpired(64);
        BlockPos position = pos(2, 1, 2);
        level.addBlockEntityTicker(new PendingProducer(position, new ProbeTicker(position, true)));
    }

    private static void prepareFixture() {
        for (int dz = 0; dz < 16; dz++) {
            for (int dx = 0; dx < 16; dx++) {
                level.setBlock(pos(dx, 0, dz), Blocks.STONE.defaultBlockState(), Block.UPDATE_CLIENTS);
                for (int dy = 1; dy <= 4; dy++) {
                    level.setBlock(pos(dx, dy, dz), Blocks.AIR.defaultBlockState(), Block.UPDATE_CLIENTS);
                }
            }
        }
        set(2, 1, 2, Blocks.STICKY_PISTON.defaultBlockState().setValue(PistonBaseBlock.FACING, Direction.EAST));
        set(3, 1, 2, Blocks.GOLD_BLOCK.defaultBlockState());
        set(11, 1, 11, Blocks.TNT.defaultBlockState());
        for (int dz = 8; dz <= 14; dz++) {
            set(8, 1, dz, Blocks.OBSIDIAN.defaultBlockState());
            set(14, 1, dz, Blocks.OBSIDIAN.defaultBlockState());
        }
    }

    private static void traceInput(MinecraftServer server, int step) {
        switch (step) {
            case 0, 30 -> {
                level.getRandom().setSeed(4_223L + step);
                set(1, 1, 2, Blocks.REDSTONE_BLOCK.defaultBlockState());
            }
            case 5, 35 -> set(1, 1, 2, Blocks.AIR.defaultBlockState());
            case 1, 31, 43 -> hotSwitch(server, true);
            case 8, 41 -> hotSwitch(server, false);
            case 12 -> {
                level.getRandom().setSeed(937_447L);
                set(10, 1, 11, Blocks.REDSTONE_BLOCK.defaultBlockState());
            }
            case 13 -> set(10, 1, 11, Blocks.AIR.defaultBlockState());
            case 40 -> command(server, "tick freeze");
            case 42 -> command(server, "tick unfreeze");
            default -> { }
        }
    }

    private static void duplicationInput(MinecraftServer server, int step) {
        switch (step) {
            case 1, 125 -> TntDupeFixture.press(level, dupeOrigin());
            case 2, 24, 145 -> hotSwitch(server, true);
            case 20, 126 -> hotSwitch(server, false);
            default -> { }
        }
    }

    private static BlockPos dupeOrigin() {
        return pos(4, 7, 1);
    }

    private static void hotSwitch(MinecraftServer server, boolean enable) {
        if (!SWITCH) {
            return;
        }
        expectedMode = enable;
        LevelTickerAccessor tickers = (LevelTickerAccessor) level;
        activeAtSwitch = new ListSnapshot(tickers.roeVerification$activeTickers());
        pendingAtSwitch = new ListSnapshot(tickers.roeVerification$pendingTickers());
        command(server, "carpet-roe fastBlockEntityTickerRemoval " + enable);
    }

    private static void command(MinecraftServer server, String command) {
        server.getCommands().performPrefixedCommand(server.createCommandSourceStack(), command);
    }

    private static void set(int dx, int dy, int dz, BlockState state) {
        level.setBlock(pos(dx, dy, dz), state, Block.UPDATE_ALL);
    }

    private static BlockPos pos(int dx, int dy, int dz) {
        return new BlockPos(X + dx, floor + dy, Z + dz);
    }

    private static boolean inFixture(Level world, BlockPos pos) {
        return recording && world == level && pos.getX() >= X && pos.getX() < X + 16
                && pos.getZ() >= Z && pos.getZ() < Z + 16 && pos.getY() >= floor - 4 && pos.getY() <= upperY();
    }

    private static int upperY() {
        return floor + (DUPLICATION ? 14 : 6);
    }

    public static void blockChange(Level world, BlockPos pos, BlockState state) {
        if (inFixture(world, pos)) {
            events.add(tick - WARMUP + "\tblock\t" + pos.toShortString() + "\t" + state);
        }
    }

    public static void neighbor(Level world, BlockPos pos, Block source, Orientation orientation, boolean moving) {
        if (inFixture(world, pos)) {
            events.add(tick - WARMUP + "\tneighbor\t" + pos.toShortString() + "\t"
                    + BuiltInRegistries.BLOCK.getKey(source) + "\t" + orientation + "\t" + moving);
        }
    }

    public static void piston(Level world, BlockPos pos, PistonMovingBlockEntity piston) {
        if (inFixture(world, pos)) {
            events.add(tick - WARMUP + "\tpiston\t" + pos.toShortString() + "\t" + describe(piston));
        }
    }

    public static void tnt(PrimedTnt tnt, String event) {
        if (inFixture(tnt.level(), tnt.blockPosition())) {
            if (event.equals("tnt_explode")) {
                // Background world updates in separate JVMs can consume RNG calls between inputs.
                // Give each tested blast the same input, then trace its actual ordered effects.
                level.getRandom().setSeed(66_502_117L + tntExploded++);
            } else {
                tntSpawned++;
            }
            events.add(tick - WARMUP + "\t" + event + "\t" + describe(tnt));
        }
    }

    public static void seedPriming(Level world, double x, double y, double z) {
        if (recording && inFixture(world, BlockPos.containing(x, y, z))) {
            world.getRandom().setSeed(937_447L + tntSpawned);
        }
    }

    private static String describe(PistonMovingBlockEntity piston) {
        return piston.getDirection() + "," + piston.isExtending() + "," + piston.isSourcePiston()
                + "," + piston.getProgress(0) + "," + piston.getProgress(1) + "," + piston.getMovedState();
    }

    private static String describe(PrimedTnt tnt) {
        return tnt.getFuse() + "," + tnt.position() + "," + tnt.getDeltaMovement();
    }

    private static String snapshot() {
        long hash = 0xcbf29ce484222325L;
        StringBuilder states = new StringBuilder();
        for (int dz = 0; dz < 16; dz++) {
            for (int dx = 0; dx < 16; dx++) {
                for (int y = floor - 4; y <= upperY(); y++) {
                    BlockPos position = new BlockPos(X + dx, y, Z + dz);
                    BlockState state = level.getBlockState(position);
                    hash = (hash ^ Block.getId(state)) * 0x100000001b3L;
                    if (state.is(Blocks.MOVING_PISTON) && level.getBlockEntity(position) instanceof PistonMovingBlockEntity piston) {
                        states.append(" B36[").append(position.toShortString()).append(':').append(describe(piston)).append(']');
                    }
                }
            }
        }
        nearbyTnt().stream().sorted(Comparator.comparingInt(PrimedTnt::getId)).forEach(entity ->
                states.append(" TNT[").append(describe(entity)).append(']'));
        if (DUPLICATION) {
            states.append(" source_tnt=").append(TntDupeFixture.retainedTnt(level, dupeOrigin()));
        }
        return Long.toUnsignedString(hash, 16) + states;
    }

    private static List<PrimedTnt> nearbyTnt() {
        return level.getEntitiesOfClass(PrimedTnt.class,
                new AABB(X, floor - 4, Z, X + 16, upperY() + 1, Z + 16));
    }

    private static void writeResults() {
        Path output = Path.of(System.getProperty(PREFIX + "output", "roe-verification.tsv"));
        ticks.addFirst("tick\tepoch_ms\tduration_ns\tresident_callbacks\tstate");
        try {
            Files.write(output, ticks);
            if (TRACE) {
                Files.write(output.resolveSibling(output.getFileName() + ".events.tsv"), events);
            }
        } catch (IOException exception) {
            throw new UncheckedIOException(exception);
        }
    }

    private record ProbeTicker(BlockPos getPos, boolean isRemoved) implements TickingBlockEntity {
        @Override
        public void tick() {
            residentTicks++;
        }

        @Override
        public String getType() {
            return "roe_verification";
        }
    }

    private record PendingProducer(BlockPos getPos, ProbeTicker pending) implements TickingBlockEntity {
        @Override
        public boolean isRemoved() {
            return false;
        }

        @Override
        public void tick() {
            level.addBlockEntityTicker(pending);
        }

        @Override
        public String getType() {
            return "roe_verification_pending";
        }
    }

    private record ListSnapshot(List<TickingBlockEntity> list, Object[] entries, Iterator<TickingBlockEntity> iterator,
                                int cursor) {
        private ListSnapshot(List<TickingBlockEntity> list) {
            this(list, list.toArray(), list.iterator(), list.isEmpty() ? 0 : 1);
            if (cursor > 0 && iterator.next() != entries[0]) {
                throw new IllegalStateException("Unexpected initial ticker at iterator cursor");
            }
        }

        private void verify(List<TickingBlockEntity> current) {
            if (current != list || list.size() != entries.length) {
                throw new IllegalStateException("Ticker list identity or size changed on rule switch");
            }
            for (int index = 0; index < entries.length; index++) {
                if (list.get(index) != entries[index] || (index >= cursor && iterator.next() != entries[index])) {
                    throw new IllegalStateException("Ticker reference or iterator position changed on rule switch at " + index);
                }
            }
            if (iterator.hasNext()) {
                throw new IllegalStateException("Iterator length changed on rule switch");
            }
        }
    }
}
