package dev.roe.carpet.addition.verify;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import dev.roe.carpet.addition.checkpoint.storage.FixedC2meTerrain;
import dev.roe.carpet.addition.checkpoint.storage.FixedC2meAccess;
import dev.roe.carpet.addition.checkpoint.storage.FixedC2meActiveTerrain;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.Future;
import java.util.concurrent.Executor;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongFunction;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.chunk.storage.RegionStorageInfo;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class FixedC2meTerrainProbe {
    private static final Logger LOGGER = LoggerFactory.getLogger("ROE fixed C2ME terrain verification");
    private static final Executor WORKER = task -> Thread.ofVirtual().name("terrain-verification-output").start(task);
    private static Request request;
    private static ActiveRequest activeRequest;
    private static ActiveSealed activeSealed;
    private static Selected held;
    private static volatile CancelGate cancellation;

    private FixedC2meTerrainProbe() {}

    private record Request(ServerLevel level, ChunkPos pos, String id, boolean hold) {}
    private record ActiveRequest(ServerLevel level, String id, int millis) {}
    private record ActiveSealed(ActiveRequest request, FixedC2meActiveTerrain.Cut cut) {}
    private record Selected(Request request, FixedC2meTerrain.Cut cut) {}
    private record CancelGate(ServerLevel level, ChunkPos pos, AtomicBoolean used, CompletableFuture<Void> release) {}

    public static void register(CommandDispatcher<CommandSourceStack> dispatcher) {
        if (!Boolean.getBoolean(FixedC2meTerrain.ENABLE)) {
            return;
        }
        dispatcher.register(Commands.literal("roeterrainprobe")
                .requires(source -> source.getEntity() == null && source.permissions()
                        .hasPermission(net.minecraft.server.permissions.Permissions.COMMANDS_ADMIN))
                .then(Commands.literal("stats").executes(context -> {
                    LOGGER.info("ROE_TERRAIN_PROBE stats {}", FixedC2meTerrain.stats(context.getSource().getLevel()));
                    return 1;
                }))
                .then(Commands.literal("state").then(Commands.argument("x", IntegerArgumentType.integer())
                    .then(Commands.argument("z", IntegerArgumentType.integer()).executes(context -> {
                        ServerLevel level = context.getSource().getLevel();
                        ChunkPos pos = position(context);
                        try {
                            LOGGER.info("ROE_TERRAIN_PROBE state dimension={} pos={} {}", level.dimension().identifier(),
                                    pos, FixedC2meTerrain.state(level, pos));
                        } catch (RuntimeException busy) {
                            LOGGER.info("ROE_TERRAIN_PROBE state busy {}", busy.getMessage());
                        }
                        return 1;
                    }))))
                .then(cutCommand("cut", false))
                .then(cutCommand("hold", true))
                .then(FixedC2meStageProbe.command("combined", false))
                .then(FixedC2meStageProbe.command("combinedCheckpoint", true))
                .then(Commands.literal("active")
                        .then(Commands.argument("id", StringArgumentType.word())
                                .then(Commands.argument("millis", IntegerArgumentType.integer(1, 2000))
                                        .executes(context -> {
                                            String id = StringArgumentType.getString(context, "id");
                                            if (activeRequest != null || activeSealed != null
                                                    || !id.matches("[a-z0-9][a-z0-9-]{0,40}")) {
                                                return 0;
                                            }
                                            activeRequest = new ActiveRequest(context.getSource().getLevel(), id,
                                                    IntegerArgumentType.getInteger(context, "millis"));
                                            return 1;
                                        }))))
                .then(Commands.literal("exportactive").executes(context -> {
                    var sealed = activeSealed;
                    if (sealed == null || context.getSource().getServer() != sealed.request().level().getServer()) {
                        return 0;
                    }
                    activeSealed = null;
                    exportActive(sealed.request(), sealed.cut());
                    return 1;
                }))
                .then(Commands.literal("nativefault").executes(context -> {
                    var level = context.getSource().getLevel();
                    WORKER.execute(() -> nativeFault(level));
                    return 1;
                }))
                .then(Commands.literal("partial").then(Commands.argument("x", IntegerArgumentType.integer())
                    .then(Commands.argument("z", IntegerArgumentType.integer()).executes(context -> {
                        var level = context.getSource().getLevel();
                        var pos = position(context);
                        level.getChunkSource().getChunkFuture(pos.x(), pos.z(), ChunkStatus.EMPTY, true)
                                .whenComplete((result, failure) -> LOGGER.info(
                                        "ROE_TERRAIN_PROBE partial_read dimension={} pos={} success={}",
                                        level.dimension().identifier(), pos, failure == null && result.isSuccess()));
                        return 1;
                    }))))
                .then(Commands.literal("armcancel").then(Commands.argument("x", IntegerArgumentType.integer())
                    .then(Commands.argument("z", IntegerArgumentType.integer()).executes(context -> {
                        if (cancellation != null) {
                            return 0;
                        }
                        cancellation = new CancelGate(context.getSource().getLevel(), position(context),
                                new AtomicBoolean(), new CompletableFuture<Void>().completeOnTimeout(null, 10, TimeUnit.SECONDS));
                        LOGGER.info("ROE_TERRAIN_PROBE cancel_armed");
                        return 1;
                    }))))
                .then(Commands.literal("reticket").executes(context -> {
                    var gate = cancellation;
                    if (gate == null || !gate.used().get()) {
                        return 0;
                    }
                    gate.level().getChunkSource().updateChunkForced(gate.pos(), true);
                    LOGGER.info("ROE_TERRAIN_PROBE cancel_reticketed");
                    return 1;
                }))
                .then(Commands.literal("releasecancel").executes(context -> {
                    var gate = cancellation;
                    if (gate == null) {
                        return 0;
                    }
                    cancellation = null;
                    gate.release().complete(null);
                    return 1;
                }))
                .then(Commands.literal("release").executes(context -> {
                    var selected = held;
                    if (selected == null) {
                        return 0;
                    }
                    held = null;
                    export(selected);
                    return 1;
                })));
    }

    private static void nativeFault(ServerLevel level) {
        var pos = new ChunkPos(32, 0);
        try {
            var folder = Files.createDirectory(Path.of("roe-native-fault"));
            Files.createDirectory(folder.resolve("r.1.0.mca"));
            var type = Class.forName("com.ishland.c2me.rewrites.chunkio.common.C2MEStorageThread");
            var constructor = type.getConstructor(RegionStorageInfo.class, Path.class, boolean.class, LongFunction.class);
            var storage = constructor.newInstance(new RegionStorageInfo("roe-verification", level.dimension(), "chunk"),
                    folder, false, null);
            try {
                var tag = new CompoundTag();
                tag.putString("Fixture", "Blocked native region file");
                var queued = (Future<?>) type.getMethod("setChunkData", long.class, CompoundTag.class)
                        .invoke(storage, pos.pack(), tag);
                queued.get(5, TimeUnit.SECONDS);
                var flush = (Future<?>) type.getMethod("flush", boolean.class).invoke(storage, true);
                flush.get(5, TimeUnit.SECONDS);
                LOGGER.info("ROE_TERRAIN_PROBE native_fault_worker_returned");
            } finally {
                ((Future<?>) type.getMethod("close").invoke(storage)).get(5, TimeUnit.SECONDS);
            }
        } catch (Exception error) {
            LOGGER.error("ROE_TERRAIN_PROBE native_fault_fixture_failed", error);
        }
    }

    public static CompletionStage<?> holdLightFence(Object context, CompletionStage<?> original) {
        var gate = cancellation;
        if (gate == null) {
            return original;
        }
        var owner = FixedC2meAccess.owner(context);
        if (owner.level() != gate.level() || !owner.pos().equals(gate.pos()) || !gate.used().compareAndSet(false, true)) {
            return original;
        }
        LOGGER.info("ROE_TERRAIN_PROBE cancel_held dimension={} pos={}", owner.level().dimension().identifier(), owner.pos());
        return original.thenCompose(value -> gate.release());
    }

    private static LiteralArgumentBuilder<CommandSourceStack> cutCommand(String literal, boolean hold) {
        return Commands.literal(literal).then(Commands.argument("x", IntegerArgumentType.integer())
                .then(Commands.argument("z", IntegerArgumentType.integer())
                .then(Commands.argument("id", StringArgumentType.word()).executes(context -> {
                    String id = StringArgumentType.getString(context, "id");
                    if (request != null || hold && held != null || !id.matches("[a-z0-9][a-z0-9-]{0,40}")) {
                        return 0;
                    }
                    request = new Request(context.getSource().getLevel(), position(context), id, hold);
                    return 1;
                }))));
    }

    private static ChunkPos position(com.mojang.brigadier.context.CommandContext<CommandSourceStack> context) {
        return new ChunkPos(IntegerArgumentType.getInteger(context, "x"), IntegerArgumentType.getInteger(context, "z"));
    }

    public static void boundary(MinecraftServer server) {
        FixedC2meStageProbe.boundary(server);
        var currentActive = activeRequest;
        if (currentActive != null && currentActive.level().getServer() == server) {
            activeRequest = null;
            activeTerrain(server, currentActive);
        }
        var current = request;
        if (current == null || server != current.level().getServer()) {
            return;
        }
        request = null;
        FixedC2meTerrain.Cut cut;
        long start = System.nanoTime();
        try {
            cut = FixedC2meTerrain.selectColdForVerification(current.level(), current.pos());
        } catch (RuntimeException error) {
            LOGGER.info("ROE_TERRAIN_PROBE reject id={} gt={} reason={}", current.id(),
                    current.level().getGameTime(), error.getMessage());
            return;
        }
        LOGGER.info("ROE_TERRAIN_PROBE sealed id={} gt={} sequence={} version={} collect_ns={}",
                current.id(), cut.tick(), cut.sequence(), cut.version().describe(), System.nanoTime() - start);
        var selected = new Selected(current, cut);
        if (current.hold()) {
            held = selected;
        } else {
            export(selected);
        }
    }

    private static void activeTerrain(MinecraftServer server, ActiveRequest request) {
        long started = System.nanoTime();
        FixedC2meActiveTerrain.Cut cut;
        try {
            cut = FixedC2meActiveTerrain.captureForVerification(
                    server, started + TimeUnit.MILLISECONDS.toNanos(request.millis()));
        } catch (Exception error) {
            LOGGER.info("ROE_TERRAIN_ACTIVE reject id={} gt={} collect_ns={} reason={}", request.id(),
                    request.level().getGameTime(), System.nanoTime() - started, error.getMessage());
            return;
        }
        LOGGER.info("ROE_TERRAIN_ACTIVE sealed id={} gt={} collect_ns={} residents={} dimensions={}", request.id(),
                cut.tick(), System.nanoTime() - started, cut.residents().size(), cut.dimensions());
        activeSealed = new ActiveSealed(request, cut);
    }

    private static void exportActive(ActiveRequest request, FixedC2meActiveTerrain.Cut cut) {
        WORKER.execute(() -> {
            Path directory = Path.of("roe-terrain-active", request.id());
            try {
                Files.createDirectories(directory.getParent());
                Files.createDirectory(directory);
                for (var resident : cut.residents()) {
                    var dimension = resident.dimension().identifier();
                    Path file = directory.resolve(dimension.getNamespace()).resolve(dimension.getPath())
                            .resolve(resident.position().x() + "_" + resident.position().z() + ".nbt");
                    Files.createDirectories(file.getParent());
                    NbtIo.writeCompressed(resident.encode(), file);
                }
                LOGGER.info("ROE_TERRAIN_ACTIVE exported id={} gt={} residents={}", request.id(), cut.tick(),
                        cut.residents().size());
            } catch (Exception error) {
                LOGGER.error("ROE_TERRAIN_ACTIVE export failed for " + request.id(), error);
            }
        });
    }

    private static void export(Selected selected) {
        var current = selected.request();
        var cut = selected.cut();
        FixedC2meTerrain.resolve(cut, WORKER).orTimeout(10, TimeUnit.SECONDS).whenCompleteAsync((tag, failure) -> {
            try {
                if (failure != null) {
                    throw new IllegalStateException("Cut payload not verified", failure);
                }
                Path directory = Path.of("roe-terrain-probe");
                Files.createDirectories(directory);
                NbtIo.writeCompressed(tag, directory.resolve(current.id() + ".nbt"));
                LOGGER.info("ROE_TERRAIN_PROBE exported id={} gt={}", current.id(), cut.tick());
            } catch (Exception error) {
                LOGGER.info("ROE_TERRAIN_PROBE export_failed id={} reason={}", current.id(), error.toString());
            } finally {
                FixedC2meTerrain.release(cut);
            }
        }, WORKER);
    }
}
