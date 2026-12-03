package dev.roe.fixture.gcaams;

import carpet.patches.EntityPlayerMPFake;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.StringArgumentType;
import dev.roe.carpet.addition.checkpoint.storage.GcaAmsOwners;
import java.nio.file.Files;
import java.nio.file.Path;
import java.lang.reflect.Field;
import java.util.HashSet;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.world.level.TicketStorage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class GcaAmsProbe {
    private static final Logger LOGGER = LoggerFactory.getLogger("GCA AMS owner verification");
    private static final Field TICKETS = ticketField();
    private static Request queued;

    private record Request(String name, boolean checkpoint) {}

    private GcaAmsProbe() {}

    public static void register(CommandDispatcher<CommandSourceStack> commands) {
        commands.register(Commands.literal("roegcaams").requires(source -> source.getEntity() == null)
                .then(Commands.argument("name", StringArgumentType.word())
                        .then(Commands.literal("normal").executes(context -> queue(
                                StringArgumentType.getString(context, "name"), false)))
                        .then(Commands.literal("checkpoint").executes(context -> queue(
                                StringArgumentType.getString(context, "name"), true)))));
    }

    private static int queue(String name, boolean checkpoint) {
        if (queued != null || !name.matches("[a-z0-9-]{1,32}")) {
            return 0;
        }
        queued = new Request(name, checkpoint);
        return 1;
    }

    public static void atBoundary(MinecraftServer server) {
        var request = queued;
        if (request == null) {
            return;
        }
        queued = null;
        long tick = server.overworld().getGameTime();
        long start = System.nanoTime();
        try {
            var ids = new HashSet<UUID>();
            if (request.checkpoint()) {
                for (var player : server.getPlayerList().getPlayers()) {
                    if (player instanceof EntityPlayerMPFake) {
                        ids.add(player.getUUID());
                    }
                }
            }
            var overlay = GcaAmsOwners.capture(server, ids, request.checkpoint(),
                    start + TimeUnit.SECONDS.toNanos(1));
            var tickets = (TicketStorage) TICKETS.get(server.overworld().getChunkSource());
            var note = tickets.getTickets(0L).stream().filter(ticket -> {
                var type = BuiltInRegistries.TICKET_TYPE.getKey(ticket.getType());
                return type != null && type.toString().equals("carpetamsaddition:note_block_loader");
            }).findFirst().orElse(null);
            long noteTimeout = note == null ? 0 : note.getType().timeout();
            long duration = System.nanoTime() - start;
            Thread.ofVirtual().name("gca-ams-file-verifier").start(() -> {
                try {
                    var output = Files.createDirectories(Path.of("evidence", request.name()));
                    overlay.apply(output, System.nanoTime() + TimeUnit.SECONDS.toNanos(10), () -> true);
                    LOGGER.info("ROE_GCA_AMS captured label={} tick={} files={} absent={} actors={} noteTimeout={} captureNs={}",
                            request.name(), tick, overlay.files().size(), overlay.absentFiles().size(), ids.size(), noteTimeout, duration);
                } catch (Exception problem) {
                    LOGGER.error("ROE_GCA_AMS materialization failed", problem);
                }
            });
        } catch (Exception problem) {
            LOGGER.info("ROE_GCA_AMS refused label={} tick={} reason={}", request.name(), tick, problem.getMessage(), problem);
        }
    }

    private static Field ticketField() {
        try {
            var result = ServerChunkCache.class.getDeclaredField("ticketStorage");
            result.setAccessible(true);
            return result;
        } catch (ReflectiveOperationException error) {
            throw new ExceptionInInitializerError(error);
        }
    }
}
