package dev.roe.carpet.addition.commandgui.inventory;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.nio.channels.Channels;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import net.minecraft.core.UUIDUtil;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.storage.LevelResource;

/** World-local server-thread index for the existing Command-GUI v1 inventory transport. */
public final class CommandGuiInventory implements AutoCloseable {
    public static final int REQUEST_LIMIT = 16 * 1024;
    public static final int PART_BYTES = 24 * 1024;
    public static final int RESPONSE_LIMIT = 16 * 1024 * 1024;
    private static final int MAX_VIEWERS = 256;
    private static final int MAX_ROSTER = 4096;
    private static final int REQUESTS_PER_VIEWER = 16;
    private static final int MAX_REQUESTS_PER_TICK = 256;
    private static final int MAX_DISK_PENDING = 32;
    private static final int MAX_ONLINE_PER_TICK = 8;
    private static final int MAX_STARTS_PER_TICK = 8;
    private static final int MAX_PARTS_PER_TICK = 64;
    private static final int MAX_KNOWN_TEMPLATES = 4096;
    private static final int MAX_OUTBOUND_BYTES = 2 * RESPONSE_LIMIT;
    private static final long REQUEST_SPACING = TimeUnit.MILLISECONDS.toNanos(250);
    private static final long WORK_TIMEOUT = TimeUnit.SECONDS.toNanos(48);
    private static final Gson JSON = new GsonBuilder().disableHtmlEscaping().create();

    public interface Sender {
        boolean available(ServerPlayer player);

        void send(ServerPlayer player, long transferId, int partIndex, int partCount, int totalBytes, byte[] bytes);
    }

    private enum Operation {
        SUBSCRIBE, REFRESH, VERIFY, UNSUBSCRIBE
    }

    private record Request(Operation operation, String id, boolean live, boolean force, UUID target,
                           String epoch, long revision, long acceptedAt) {}

    private static final class Session {
        final ServerPlayer player;
        final ArrayDeque<Request> waiting = new ArrayDeque<>();
        final Set<String> templates = new HashSet<>();
        long nextRequest;
        long nextRejection;
        long cursor = -1;
        long lastAdmissionTick = -1;
        int admissions;
        boolean subscribed;
        boolean live;
        boolean rebaseline;
        Active active;
        Transfer transfer;
        CommandGuiInventoryLedger.Message rejection;

        Session(ServerPlayer player) {
            this.player = player;
            nextRequest = System.nanoTime();
            nextRejection = nextRequest;
        }
    }

    private static final class Active {
        final Request request;
        final long expires;
        Scan scan;
        boolean reading;
        boolean syncedBeforeAck;
        boolean completed;
        boolean failed;
        CommandGuiInventoryLedger.Row row;
        ServerPlayer holder;
        String problem;

        Active(Request request, long now) {
            this.request = request;
            this.expires = now + WORK_TIMEOUT;
        }
    }

    private static final class Scan {
        final boolean all;
        final boolean force;
        final long started;
        final ArrayDeque<Read> pending = new ArrayDeque<>();
        int total;
        int remaining;

        Scan(boolean all, boolean force, long started) {
            this.all = all;
            this.force = force;
            this.started = started;
        }
    }

    private record Baseline(CommandGuiInventoryLedger.Snapshot snapshot, long completedAt, long firstRevision) {}

    private record Read(UUID id, String name, boolean fresh, Scan scan, Session viewer, Active active) {}

    private enum DiskState {
        DATA, UNCHANGED, MISSING, FAILED
    }

    private record Stamp(FileTime modified, long bytes, Object key) {}

    private record DiskResult(Read read, DiskState state, Stamp stamp, CompoundTag data, boolean readFile) {}

    private static final class Transfer {
        final long id;
        final byte[] bytes;
        final String type;
        final long revision;
        final long generation;
        final Set<String> templates;
        final Active active;
        int cursor;

        Transfer(long id, byte[] bytes, String type, long revision, long generation, Set<String> templates, Active active) {
            this.id = id;
            this.bytes = bytes;
            this.type = type;
            this.revision = revision;
            this.generation = generation;
            this.templates = templates;
            this.active = active;
        }

        int parts() {
            return (bytes.length + PART_BYTES - 1) / PART_BYTES;
        }
    }

    private final MinecraftServer server;
    private final InventoryPolicy policy;
    private final Sender sender;
    private final Path playerFiles;
    private final CommandGuiInventoryLedger index = new CommandGuiInventoryLedger();
    private final Map<UUID, Session> sessions = new LinkedHashMap<>();
    private final Map<UUID, Stamp> stamps = new HashMap<>();
    private final ArrayDeque<Read> priority = new ArrayDeque<>();
    private final ArrayBlockingQueue<DiskResult> finishedReads = new ArrayBlockingQueue<>(MAX_DISK_PENDING);
    private final ExecutorService disk = Executors.newSingleThreadExecutor(task -> {
        Thread worker = new Thread(task, "Carpet ROE inventory files");
        worker.setDaemon(true);
        return worker;
    });
    private Scan scanning;
    private Baseline baseline;
    private Map<UUID, String> trustedRoster = Map.of();
    private Set<UUID> blockedProfiles = Set.of();
    private volatile boolean closed;
    private long tick;
    private long nextOnline;
    private long nextOffline;
    private long nextConsistency;
    private long sequence;
    private long generation;
    private int admissionRemaining = MAX_REQUESTS_PER_TICK;
    private int diskPending;
    private int outbound;
    private int onlineRemaining;
    private int sendRotation;
    private long onlineReads;
    private long offlineReads;
    private long fulls;
    private long deltas;
    private long acks;
    private long errors;
    private long parts;
    private long requestsReceived;
    private long requestsAccepted;
    private long requestDrops;
    private long fastSubscribes;
    private long timeouts;
    private long unchangedFiles;
    private long missingFiles;
    private long failedFiles;
    private long lastFullScanMs;
    private long lastFirstPartMs;
    private long lastResponseMs;

    public CommandGuiInventory(MinecraftServer server, InventoryPolicy policy, Sender sender) {
        this.server = Objects.requireNonNull(server);
        this.policy = Objects.requireNonNull(policy);
        this.sender = Objects.requireNonNull(sender);
        this.playerFiles = server.getWorldPath(LevelResource.PLAYER_DATA_DIR).toAbsolutePath().normalize();
    }

    /** Must be invoked from the server play thread. */
    public void request(ServerPlayer player, String json) {
        requestsReceived++;
        if (closed || !connected(player) || !sender.available(player)) {
            requestDrops++;
            return;
        }
        Session session = sessions.get(player.getUUID());
        if (session != null && session.player != player) {
            discard(session);
            sessions.remove(player.getUUID());
            session = null;
        }
        if (admissionRemaining <= 0 || session != null && !admit(session)) {
            requestDrops++;
            return;
        }
        admissionRemaining--;
        Request request;
        try {
            request = parse(json, System.nanoTime());
        } catch (IllegalArgumentException malformed) {
            requestDrops++;
            return;
        }
        if (request.operation == Operation.UNSUBSCRIBE) {
            if (session != null) {
                discard(session);
                sessions.remove(player.getUUID());
            }
            return;
        }
        if (session == null) {
            if (sessions.size() == MAX_VIEWERS) {
                requestDrops++;
                return;
            }
            session = new Session(player);
            sessions.put(player.getUUID(), session);
            admit(session);
        }
        if (!policy.canView(player)) {
            rejectLater(session, request.id, "permission_denied", "Inventory viewing is not permitted");
        } else if (session.waiting.size() >= REQUESTS_PER_VIEWER) {
            rejectLater(session, request.id, "busy", "Too many pending inventory requests");
        } else {
            session.waiting.addLast(request);
            requestsAccepted++;
        }
    }

    public void tick() {
        if (closed) {
            return;
        }
        ++tick;
        admissionRemaining = MAX_REQUESTS_PER_TICK;
        long now = System.nanoTime();
        refreshScope();
        removeDisconnected();
        beginWaiting(now);
        chooseScan(now);
        onlineRemaining = MAX_ONLINE_PER_TICK;
        drainFiles();
        runReads(priority);
        if (scanning != null) {
            runReads(scanning.pending);
            if (scanning.remaining == 0) {
                if (scanning.all) {
                    var snapshot = index.snapshot();
                    long completedAt = System.nanoTime();
                    long firstRevision = baseline == null ? snapshot.revision() : baseline.firstRevision;
                    baseline = new Baseline(snapshot, completedAt, firstRevision);
                    lastFullScanMs = elapsedMillis(scanning.started, completedAt);
                }
                scanning = null;
            }
        }
        sendResponses();
    }

    public void invalidate() {
        if (closed) {
            return;
        }
        resetBaseline();
        stamps.clear();
    }

    private void refreshScope() {
        Map<UUID, String> roster = policy.trustedBots();
        Set<UUID> blocked = new HashSet<>();
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            UUID id = player.getUUID();
            String name = roster.get(id);
            if (name != null && !trustedOnline(player, name)) {
                blocked.add(id);
            }
        }
        if ((roster != trustedRoster && !roster.equals(trustedRoster)) || !blocked.equals(blockedProfiles)) {
            resetBaseline();
            blockedProfiles = Set.copyOf(blocked);
        }
        trustedRoster = roster;
    }

    private void resetBaseline() {
        baseline = null;
        scanning = null;
        generation++;
        nextOffline = 0;
        nextOnline = 0;
        for (Session session : sessions.values()) {
            session.rebaseline = session.subscribed;
            if (session.active != null) {
                session.active.scan = null;
            }
            if (session.transfer != null && !session.transfer.type.equals("error")) {
                cancelTransfer(session);
            }
        }
    }

    public void disconnect(ServerPlayer player) {
        Session session = sessions.get(player.getUUID());
        if (session != null && session.player == player) {
            discard(session);
            sessions.remove(player.getUUID());
        }
        if (index.row(player.getUUID()) != null) {
            nextOffline = 0;
            nextOnline = 0;
        }
    }

    public JsonObject metrics() {
        var report = new JsonObject();
        long now = System.nanoTime();
        int queued = 0;
        int active = 0;
        int sending = 0;
        long oldestQueuedMs = 0;
        for (Session session : sessions.values()) {
            queued += session.waiting.size();
            if (!session.waiting.isEmpty()) {
                oldestQueuedMs = Math.max(oldestQueuedMs, elapsedMillis(session.waiting.getFirst().acceptedAt, now));
            }
            if (session.active != null) {
                active++;
            }
            if (session.transfer != null) {
                sending++;
            }
        }
        report.addProperty("epoch", index.epoch());
        report.addProperty("revision", index.revision());
        report.addProperty("accounts", index.size());
        report.addProperty("sessions", sessions.size());
        report.addProperty("trustedAccounts", trustedRoster.size());
        report.addProperty("baselineReady", baseline != null);
        report.addProperty("baselineRevision", baseline == null ? -1 : baseline.snapshot.revision());
        report.addProperty("baselineAgeMs", baseline == null ? -1 : elapsedMillis(baseline.completedAt, now));
        report.addProperty("scanFull", scanning != null && scanning.all);
        report.addProperty("scanForced", scanning != null && scanning.force);
        report.addProperty("scanTotal", scanning == null ? 0 : scanning.total);
        report.addProperty("scanRemaining", scanning == null ? 0 : scanning.remaining);
        report.addProperty("scanAgeMs", scanning == null ? 0 : elapsedMillis(scanning.started, now));
        report.addProperty("lastFullScanMs", lastFullScanMs);
        report.addProperty("requestsReceived", requestsReceived);
        report.addProperty("requestsAccepted", requestsAccepted);
        report.addProperty("requestDrops", requestDrops);
        report.addProperty("queuedRequests", queued);
        report.addProperty("oldestQueuedMs", oldestQueuedMs);
        report.addProperty("activeRequests", active);
        report.addProperty("diskPending", diskPending);
        report.addProperty("onlineReads", onlineReads);
        report.addProperty("offlineReads", offlineReads);
        report.addProperty("unchangedFiles", unchangedFiles);
        report.addProperty("missingFiles", missingFiles);
        report.addProperty("failedFiles", failedFiles);
        report.addProperty("fulls", fulls);
        report.addProperty("deltas", deltas);
        report.addProperty("acks", acks);
        report.addProperty("errors", errors);
        report.addProperty("fastSubscribes", fastSubscribes);
        report.addProperty("timeouts", timeouts);
        report.addProperty("sending", sending);
        report.addProperty("outboundBytes", outbound);
        report.addProperty("parts", parts);
        report.addProperty("lastFirstPartMs", lastFirstPartMs);
        report.addProperty("lastResponseMs", lastResponseMs);
        return report;
    }

    private static long elapsedMillis(long start, long end) {
        return TimeUnit.NANOSECONDS.toMillis(end - start);
    }

    @Override
    public void close() {
        closed = true;
        disk.shutdownNow();
        finishedReads.clear();
        priority.clear();
        scanning = null;
        baseline = null;
        sessions.clear();
        stamps.clear();
        outbound = 0;
    }

    private void removeDisconnected() {
        var iterator = sessions.values().iterator();
        while (iterator.hasNext()) {
            Session session = iterator.next();
            if (!connected(session.player) || !sender.available(session.player)) {
                discard(session);
                iterator.remove();
            } else if (!policy.canView(session.player)) {
                limitUnauthorized(session);
            }
        }
        for (UUID id : new ArrayList<>(index.ids())) {
            String name = policy.trustedName(id);
            ServerPlayer live = server.getPlayerList().getPlayer(id);
            if (name == null || live != null && !trustedOnline(live, name)) {
                index.set(id, null);
                stamps.remove(id);
            }
        }
    }

    private void limitUnauthorized(Session session) {
        if (session.transfer != null && !session.transfer.type.equals("error")) {
            cancelTransfer(session);
        }
        if (session.active != null) {
            rejectLater(session, session.active.request.id, "permission_denied", "Inventory viewing is not permitted");
            session.active = null;
        } else if (session.subscribed) {
            rejectLater(session, "", "permission_denied", "Inventory viewing is no longer permitted");
        }
        session.waiting.clear();
        session.templates.clear();
        session.subscribed = false;
        session.cursor = -1;
    }

    private void beginWaiting(long now) {
        for (Session session : sessions.values()) {
            if (!policy.canView(session.player)) {
                continue;
            }
            if (session.active == null && !session.waiting.isEmpty() && now - session.nextRequest >= 0) {
                session.active = new Active(session.waiting.removeFirst(), now);
                session.nextRequest = now + REQUEST_SPACING;
            }
            Active active = session.active;
            if (active == null || active.completed || session.transfer != null) {
                continue;
            }
            if (now - active.expires >= 0) {
                timeouts++;
                active.problem = "Inventory reading did not complete in time";
                active.completed = true;
                active.failed = true;
            } else if (active.request.operation == Operation.VERIFY && !active.reading) {
                active.reading = true;
                String name = policy.trustedName(active.request.target);
                if (name == null) {
                    active.completed = true;
                    active.failed = true;
                    active.problem = "The target is not a trusted inventory holder";
                } else {
                    priority.addLast(new Read(active.request.target, name, true, null, session, active));
                }
            }
        }
    }

    private void chooseScan(long now) {
        boolean demand = false;
        boolean force = false;
        boolean quickRefresh = false;
        boolean push = false;
        for (Session session : sessions.values()) {
            push |= session.subscribed && (session.live || session.rebaseline);
            Active active = session.active;
            if (needsScan(active)) {
                if (active.scan == null && canJoinScan(active.request, scanning)) {
                    active.scan = scanning;
                }
                if (active.scan == null) {
                    demand = true;
                    force |= active.request.force;
                    quickRefresh |= active.request.operation == Operation.REFRESH && !active.request.force;
                }
            }
        }
        if (scanning != null) {
            if (!quickRefresh || scanning.all) {
                return;
            }
            // A partial background scan cannot satisfy a refresh. The new full pass covers its work.
            scanning = null;
        }
        if (!demand && !push && baseline != null) {
            return;
        }
        var timing = policy.timing();
        boolean consistency = tick >= nextConsistency && (!quickRefresh || force);
        boolean all = demand || baseline == null || consistency;
        boolean online = all || tick >= nextOnline;
        boolean offline = all || tick >= nextOffline || consistency;
        if (!online && !offline) {
            return;
        }
        if (trustedRoster.size() > MAX_ROSTER) {
            for (Session session : sessions.values()) {
                if (session.active != null && session.active.request.operation != Operation.VERIFY) {
                    session.active.completed = true;
                    session.active.failed = true;
                    session.active.problem = "The trusted inventory roster exceeds the index capacity";
                }
                if (session.subscribed) {
                    rejectLater(session, "", "busy", "The trusted inventory roster exceeds the index capacity");
                    session.subscribed = false;
                }
            }
            return;
        }
        var scan = new Scan(all, force || consistency, now);
        trustedRoster.forEach((id, name) -> {
            ServerPlayer current = server.getPlayerList().getPlayer(id);
            if (!blockedProfiles.contains(id) && (current == null ? offline : online)) {
                scan.pending.addLast(new Read(id, name, scan.force, scan, null, null));
                scan.remaining++;
            }
        });
        scan.total = scan.remaining;
        scanning = scan;
        if (all) {
            for (Session session : sessions.values()) {
                Active active = session.active;
                if (needsScan(active) && active.scan == null) {
                    active.scan = scan;
                }
            }
        }
        if (online) {
            nextOnline = tick + Math.max(1, timing.fingerprintTicks());
        }
        if (offline) {
            nextOffline = tick + 20L * Math.max(1, timing.offlineScanSeconds());
        }
        if (consistency) {
            nextConsistency = tick + 20L * Math.max(1, timing.consistencySeconds());
        }
    }

    private static boolean canJoinScan(Request request, Scan scan) {
        if (scan == null || !scan.all) {
            return false;
        }
        return request.operation == Operation.SUBSCRIBE
                || (request.force ? scan.force : scan.started - request.acceptedAt >= 0);
    }

    private boolean needsScan(Active active) {
        return active != null && !active.completed && (active.request.operation == Operation.REFRESH
                || active.request.operation == Operation.SUBSCRIBE && baseline == null);
    }

    private void runReads(ArrayDeque<Read> pending) {
        int attempts = Math.min(48, pending.size());
        for (int i = 0; i < attempts; i++) {
            Read read = pending.removeFirst();
            if (obsolete(read)) {
                continue;
            }
            if (!submit(read)) {
                pending.addLast(read);
            }
        }
    }

    private boolean submit(Read read) {
        String name = policy.trustedName(read.id);
        ServerPlayer present = server.getPlayerList().getPlayer(read.id);
        if (!read.name.equals(name) || present != null && !trustedOnline(present, name)) {
            index.set(read.id, null);
            stamps.remove(read.id);
            finish(read, null, null, "The target is not a trusted inventory holder");
            return true;
        }
        if (present != null) {
            if (onlineRemaining == 0) {
                return false;
            }
            onlineRemaining--;
            onlineReads++;
            var contents = CommandGuiInventoryContents.online(present);
            var row = row(read, true, contents);
            publish(read, row, present);
            return true;
        }
        if (diskPending >= MAX_DISK_PENDING) {
            return false;
        }
        Stamp prior = stamps.get(read.id);
        var path = playerFiles.resolve(read.id.toString() + ".dat");
        diskPending++;
        disk.execute(() -> {
            DiskResult result = readFile(read, path, prior);
            if (!closed) {
                finishedReads.add(result);
            }
        });
        return true;
    }

    private static DiskResult readFile(Read read, Path path, Stamp prior) {
        boolean attempted = false;
        try {
            Stamp before = stamp(path);
            if (!read.fresh && before.equals(prior)) {
                return new DiskResult(read, DiskState.UNCHANGED, before, null, false);
            }
            attempted = true;
            CompoundTag data;
            try (var file = Files.newByteChannel(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
                 var input = Channels.newInputStream(file)) {
                data = NbtIo.readCompressed(input, NbtAccounter.create(8L << 20));
            }
            if (!before.equals(stamp(path))) {
                return new DiskResult(read, DiskState.FAILED, null, null, true);
            }
            if (data.contains("UUID") && data.read("UUID", UUIDUtil.LENIENT_CODEC).filter(read.id::equals).isEmpty()) {
                return new DiskResult(read, DiskState.FAILED, null, null, true);
            }
            return new DiskResult(read, DiskState.DATA, before, data, true);
        } catch (NoSuchFileException missing) {
            return new DiskResult(read, DiskState.MISSING, null, null, attempted);
        } catch (IOException | RuntimeException | StackOverflowError failure) {
            return new DiskResult(read, DiskState.FAILED, null, null, attempted);
        }
    }

    private static Stamp stamp(Path path) throws IOException {
        var attributes = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!attributes.isRegularFile() || attributes.size() <= 0 || attributes.size() > (16L << 20)) {
            throw new IOException("Unsupported inventory file");
        }
        return new Stamp(attributes.lastModifiedTime(), attributes.size(), attributes.fileKey());
    }

    private void drainFiles() {
        int applyRemaining = Math.clamp(policy.timing().offlineApplyPerTick(), 1, 16);
        for (int i = 0; i < MAX_DISK_PENDING; i++) {
            DiskResult result = finishedReads.peek();
            if (result == null) {
                return;
            }
            Read read = result.read;
            boolean discarded = obsolete(read);
            boolean needsRetry = !discarded && (!read.name.equals(policy.trustedName(read.id))
                    || server.getPlayerList().getPlayer(read.id) != null);
            boolean applies = !discarded && !needsRetry && (result.state == DiskState.DATA
                    || result.state == DiskState.FAILED || result.state == DiskState.MISSING && index.row(read.id) != null);
            // Stop at a deferred mutation so a later read of the same holder cannot overtake it.
            if (applies && applyRemaining == 0) {
                return;
            }
            finishedReads.remove();
            diskPending--;
            if (result.readFile) {
                offlineReads++;
            }
            if (discarded) {
                continue;
            }
            if (needsRetry) {
                priority.addLast(read);
                continue;
            }
            if (applies) {
                applyRemaining--;
            }
            switch (result.state) {
                case DATA -> {
                    stamps.put(read.id, result.stamp);
                    var contents = CommandGuiInventoryContents.offline(result.data, server.registryAccess());
                    publish(read, row(read, false, contents), null);
                }
                case UNCHANGED -> {
                    unchangedFiles++;
                    var row = index.row(read.id);
                    if (row == null || row.online() || !row.name().equals(read.name)
                            || !result.stamp.equals(stamps.get(read.id))) {
                        stamps.remove(read.id);
                        priority.addLast(new Read(read.id, read.name, true, read.scan, read.viewer, read.active));
                    } else {
                        finish(read, row, null, null);
                    }
                }
                case MISSING -> {
                    missingFiles++;
                    stamps.remove(read.id);
                    index.set(read.id, null);
                    finish(read, null, null, "No saved inventory is available for the target");
                }
                case FAILED -> {
                    failedFiles++;
                    stamps.remove(read.id);
                    var row = row(read, false, CommandGuiInventoryContents.unavailable("Saved inventory could not be read"));
                    index.set(read.id, row);
                    finish(read, row, null, "Saved inventory could not be read");
                }
            }
        }
    }

    private static CommandGuiInventoryLedger.Row row(Read read, boolean online, CommandGuiInventoryContents.Contents data) {
        return new CommandGuiInventoryLedger.Row(read.name, online, System.currentTimeMillis(), data);
    }

    private void publish(Read read, CommandGuiInventoryLedger.Row row, ServerPlayer holder) {
        index.set(read.id, row);
        finish(read, index.row(read.id), holder, null);
    }

    private boolean obsolete(Read read) {
        return read.scan != null && read.scan != scanning
                || read.active != null && (read.viewer.active != read.active || read.active.completed);
    }

    private static void finish(Read read, CommandGuiInventoryLedger.Row row, ServerPlayer holder, String problem) {
        if (read.scan != null) {
            read.scan.remaining--;
        }
        if (read.active != null) {
            Active active = read.active;
            active.completed = true;
            active.failed = problem != null;
            active.problem = problem;
            active.row = row;
            active.holder = holder;
        }
    }

    private void sendResponses() {
        if (sessions.isEmpty()) {
            return;
        }
        var ordered = new ArrayList<>(sessions.values());
        int startBudget = MAX_STARTS_PER_TICK;
        int partBudget = MAX_PARTS_PER_TICK;
        for (int i = 0; i < ordered.size(); i++) {
            Session session = ordered.get(Math.floorMod(sendRotation + i, ordered.size()));
            if (session.transfer == null && startBudget > 0 && outbound < MAX_OUTBOUND_BYTES - RESPONSE_LIMIT) {
                if (prepareResponse(session)) {
                    startBudget--;
                }
            }
            for (int perPlayer = 0; session.transfer != null && partBudget > 0 && perPlayer < 2; perPlayer++) {
                partBudget--;
                if (!emit(session)) {
                    break;
                }
            }
            if (partBudget == 0) {
                sendRotation += i + 1;
                return;
            }
        }
        sendRotation++;
    }

    private boolean prepareResponse(Session session) {
        if (session.rejection != null) {
            var rejection = session.rejection;
            session.rejection = null;
            transmit(session, rejection, null);
            return true;
        }
        if (!policy.canView(session.player)) {
            return false;
        }
        Active active = session.active;
        if (active != null) {
            Request request = active.request;
            if (active.failed) {
                String code = request.operation == Operation.VERIFY ? "verification_failed" : "busy";
                transmit(session, index.error(request.id, code, active.problem), active);
                return true;
            }
            if (request.operation == Operation.VERIFY && active.completed) {
                ServerPlayer current = server.getPlayerList().getPlayer(request.target);
                if (active.row == null || current != active.holder
                        || !active.row.name().equals(policy.trustedName(request.target))
                        || current != null && !trustedOnline(current, active.row.name())) {
                    transmit(session, index.error(request.id, "verification_failed",
                            "The target changed while its inventory was being verified"), active);
                } else if (!active.syncedBeforeAck && baseline != null && !session.rebaseline && session.subscribed
                        && session.live && session.cursor >= 0 && session.cursor != index.revision()) {
                    active.syncedBeforeAck = true;
                    transmit(session, liveUpdate(session), null);
                } else {
                    transmit(session, index.ack(request.id, request.target, active.row, session.templates::contains), active);
                }
                return true;
            }
            if (request.operation == Operation.SUBSCRIBE && baseline != null) {
                if (active.scan == null) {
                    fastSubscribes++;
                }
                var answer = !session.rebaseline && request.revision >= baseline.firstRevision
                        && index.canResume(request.epoch, request.revision)
                        ? index.delta(request.id, request.revision, session.templates::contains)
                        : baselineFull(request.id, session, request.live);
                transmit(session, answer, active);
                return true;
            }
            if (request.operation == Operation.REFRESH && active.scan != null && active.scan.remaining == 0) {
                transmit(session, index.full(request.id, session.templates::contains), active);
                return true;
            }
        }
        if (baseline == null) {
            return false;
        }
        if (session.subscribed && session.rebaseline) {
            transmit(session, baselineFull("", session, session.live), null);
            return true;
        }
        if (session.subscribed && session.live && session.cursor != index.revision() && !session.rebaseline) {
            transmit(session, liveUpdate(session), null);
            return true;
        }
        return false;
    }

    private CommandGuiInventoryLedger.Message baselineFull(String request, Session session, boolean live) {
        var snapshot = baseline.snapshot;
        // If history has rolled over, the ledger still has full coverage for this scope.
        return live && index.canResume(index.epoch(), snapshot.revision())
                ? index.full(request, session.templates::contains, snapshot)
                : index.full(request, session.templates::contains);
    }

    private CommandGuiInventoryLedger.Message liveUpdate(Session session) {
        return index.canResume(index.epoch(), session.cursor)
                ? index.delta("", session.cursor, session.templates::contains)
                : index.full("", session.templates::contains);
    }

    private void transmit(Session session, CommandGuiInventoryLedger.Message message, Active active) {
        byte[] bytes;
        try {
            bytes = encode(message.json());
        } catch (RuntimeException tooLarge) {
            String id = active == null ? "" : active.request.id;
            message = index.error(id, "too_large", "Inventory response exceeds the supported transaction size");
            bytes = encode(message.json());
            session.subscribed = false;
            session.rebaseline = false;
        }
        String type = message.json().get("type").getAsString();
        long revision = message.json().has("revision") ? message.json().get("revision").getAsLong() : -1;
        session.transfer = new Transfer(++sequence, bytes, type, revision, generation, message.newTemplates(), active);
        outbound += bytes.length;
    }

    private boolean emit(Session session) {
        var transfer = session.transfer;
        int begin = transfer.cursor * PART_BYTES;
        int end = Math.min(begin + PART_BYTES, transfer.bytes.length);
        try {
            sender.send(session.player, transfer.id, transfer.cursor, transfer.parts(), transfer.bytes.length,
                    Arrays.copyOfRange(transfer.bytes, begin, end));
        } catch (RuntimeException disconnected) {
            discard(session);
            return false;
        }
        if (transfer.cursor == 0 && transfer.active != null) {
            lastFirstPartMs = elapsedMillis(transfer.active.request.acceptedAt, System.nanoTime());
        }
        parts++;
        if (++transfer.cursor < transfer.parts()) {
            return true;
        }
        outbound -= transfer.bytes.length;
        session.transfer = null;
        if (session.templates.size() + transfer.templates.size() > MAX_KNOWN_TEMPLATES) {
            session.templates.clear();
        }
        if (transfer.templates.size() <= MAX_KNOWN_TEMPLATES) {
            session.templates.addAll(transfer.templates);
        }
        switch (transfer.type) {
            case "full", "delta" -> {
                if (transfer.type.equals("full")) {
                    fulls++;
                } else {
                    deltas++;
                }
                session.cursor = transfer.revision;
                if (transfer.type.equals("full") && transfer.generation == generation) {
                    session.rebaseline = false;
                }
                if (transfer.active != null) {
                    session.subscribed = true;
                    session.live = transfer.active.request.live;
                }
            }
            case "ack" -> acks++;
            case "error" -> errors++;
            default -> throw new IllegalStateException("Unsupported inventory response");
        }
        if (transfer.active != null) {
            lastResponseMs = elapsedMillis(transfer.active.request.acceptedAt, System.nanoTime());
            session.active = null;
        }
        return true;
    }

    private void discard(Session session) {
        if (session.transfer != null) {
            cancelTransfer(session);
        }
        session.waiting.clear();
        session.active = null;
        session.subscribed = false;
    }

    private void cancelTransfer(Session session) {
        outbound -= session.transfer.bytes.length;
        session.transfer = null;
    }

    private void rejectLater(Session session, String id, String code, String detail) {
        long now = System.nanoTime();
        if (session.rejection == null && now - session.nextRejection >= 0) {
            session.nextRejection = now + REQUEST_SPACING;
            session.rejection = index.error(id, code, detail);
        }
    }

    private boolean admit(Session session) {
        if (session.lastAdmissionTick != tick) {
            session.lastAdmissionTick = tick;
            session.admissions = 0;
        }
        return session.admissions++ < 2 * REQUESTS_PER_VIEWER;
    }

    private boolean connected(ServerPlayer player) {
        return server.getPlayerList().getPlayer(player.getUUID()) == player;
    }

    private boolean trustedOnline(ServerPlayer player, String exactName) {
        return exactName.equals(player.getGameProfile().name()) && policy.isTrustedFake(player);
    }

    private static Request parse(String text, long acceptedAt) {
        if (text == null || text.length() > REQUEST_LIMIT || text.getBytes(StandardCharsets.UTF_8).length > REQUEST_LIMIT) {
            throw new IllegalArgumentException("Inventory request exceeds size limit");
        }
        validateDepth(text);
        try {
            JsonObject data = JsonParser.parseString(text).getAsJsonObject();
            if (!"1".equals(data.get("v").toString())) {
                throw new IllegalArgumentException("Unsupported inventory version");
            }
            Operation op = switch (data.get("op").getAsString()) {
                case "subscribe" -> Operation.SUBSCRIBE;
                case "refresh" -> Operation.REFRESH;
                case "verify" -> Operation.VERIFY;
                case "unsubscribe" -> Operation.UNSUBSCRIBE;
                default -> throw new IllegalArgumentException("Unsupported inventory operation");
            };
            String id = data.get("id").getAsString();
            if (!id.matches("[A-Za-z0-9_.-]{1,80}")) {
                throw new IllegalArgumentException("Invalid inventory request ID");
            }
            boolean live = data.has("live") && data.get("live").getAsBoolean();
            boolean force = op == Operation.REFRESH && (!data.has("force") || data.get("force").getAsBoolean());
            UUID target = op == Operation.VERIFY ? UUID.fromString(data.get("uuid").getAsString()) : null;
            String epoch = data.has("epoch") ? data.get("epoch").getAsString() : "";
            long cursor = data.has("revision") ? Long.parseLong(data.get("revision").getAsString()) : -1;
            return new Request(op, id, live, force, target, epoch, cursor, acceptedAt);
        } catch (RuntimeException malformed) {
            throw new IllegalArgumentException("Invalid inventory request", malformed);
        }
    }

    private static void validateDepth(String text) {
        int depth = 0;
        boolean quoted = false;
        for (int i = 0; i < text.length(); i++) {
            char current = text.charAt(i);
            if (current == '\\' && quoted) {
                i++;
            } else if (current == '"') {
                quoted = !quoted;
            } else if (!quoted) {
                if ((current == '{' || current == '[') && ++depth > 24) {
                    throw new IllegalArgumentException("Inventory request nesting exceeds protocol limit");
                }
                if (current == '}' || current == ']') {
                    if (--depth < 0) {
                        throw new IllegalArgumentException("Invalid inventory request structure");
                    }
                }
            }
        }
    }

    private static byte[] encode(JsonObject message) {
        var buffer = new ByteArrayOutputStream(256);
        var bounded = new OutputStream() {
            @Override
            public void write(int value) throws IOException {
                requireSpace(1);
                buffer.write(value);
            }

            @Override
            public void write(byte[] data, int offset, int length) throws IOException {
                requireSpace(length);
                buffer.write(data, offset, length);
            }

            private void requireSpace(int length) throws IOException {
                if (length > RESPONSE_LIMIT - buffer.size()) {
                    throw new IOException("Inventory response too large");
                }
            }
        };
        try (var writer = new OutputStreamWriter(bounded, StandardCharsets.UTF_8)) {
            JSON.toJson(message, writer);
        } catch (IOException overflow) {
            throw new IllegalArgumentException(overflow);
        }
        return buffer.toByteArray();
    }
}
