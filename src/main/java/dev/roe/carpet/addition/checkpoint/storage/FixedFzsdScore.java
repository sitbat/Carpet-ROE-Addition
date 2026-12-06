package dev.roe.carpet.addition.checkpoint.storage;

import carpet.CarpetServer;
import carpet.script.CarpetContext;
import carpet.script.CarpetEventServer;
import carpet.script.CarpetScriptHost;
import carpet.script.CarpetScriptServer;
import carpet.script.Context;
import carpet.script.Expression;
import carpet.script.Module;
import carpet.script.ScriptHost;
import carpet.script.value.BooleanValue;
import carpet.script.value.FunctionValue;
import carpet.script.value.ListValue;
import carpet.script.value.MapValue;
import carpet.script.value.NumericValue;
import carpet.script.value.StringValue;
import carpet.script.value.Value;
import dev.roe.carpet.addition.checkpoint.CheckpointRestart;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.ByteTag;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.DoubleTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.LongTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;
import net.minecraft.server.MinecraftServer;

/** Continuation for the reviewed global fzsd_score Scarpet app. */
public final class FixedFzsdScore {
    public static final String APP = "fzsd_score";
    public static final Path SCRIPT = Path.of("scripts", APP + ".sc");
    public static final Path TEAM_CACHE = Path.of("scripts", APP + ".data", "team_cache.json");
    public static final String SOURCE_SHA256 = "8f0e3d65812a5f786a693ae4aeb60d8361d30cf44cec5b30510877a79d7ebeec";
    public static final String START = "__on_start";
    public static final String CLOSE = "__on_close";
    private static final String REFRESH = "refresh_player_types";
    private static final String RESTORE_PENDING = "restore_pending_for_online_players";
    private static final String SYNC_PLAYER = "sync_online_player_type";
    private static final String CONFIG = "global_config";
    private static final String CACHE = "global_team_cache";
    private static final List<String> CONSTANTS = List.of("global_app_name", "global_app_version",
            "global_carpet_version", "global_current_scoreboard_list", "global_generals_old", "global_current_generals");
    private static final Set<String> GLOBALS = Set.of("global_app_name", "global_app_version",
            "global_carpet_version", "global_current_scoreboard_list", "global_generals_old", "global_current_generals",
            CONFIG, CACHE);
    private static final Set<String> ACTOR_CALLBACKS = Set.of("__on_player_connects", "__on_player_disconnects");
    private static final int PERIOD = 20;
    private static final int MAX_QUEUE = 256;
    private static final int MAX_VALUE_DEPTH = 12;
    private static final int MAX_NODES = 8_192;
    private static final int MAX_BYTES = 1 << 19;
    private static final int MAX_STRING_BYTES = 4_096;

    private FixedFzsdScore() {}

    public static final class PendingCallbacks extends IOException {
        private PendingCallbacks() {
            super("fzsd_score has a one-tick player callback pending; retry after its next running tick");
        }
    }

    public interface HostState {
        Map<String, FunctionValue> roe$fzsdDefinitions();

        void roe$setFzsdDefinitions(Map<String, FunctionValue> definitions);

        Tag roe$fzsdDiskState();

        int roe$fzsdSaveTimeout();

        boolean roe$fzsdStartDeferred();

        void roe$deferFzsdStart(boolean defer);

        CompoundTag roe$fzsdRestoredState();

        void roe$setFzsdRestoredState(CompoundTag state);
    }

    public interface ScheduledContext {
        CarpetContext roe$fzsdContext();
    }

    public interface NumericRepresentation {
        Long roe$fzsdLongValue();
    }

    public static boolean isLoaded(MinecraftServer server) {
        var script = CarpetServer.scriptServer;
        return script != null && script.server == server && script.modules.containsKey(APP);
    }

    public static boolean isPinnedModule(Module module) {
        if (module == null || module.library() || !APP.equals(module.name()) || module.code() == null
                || module.code().length() > 24_000) {
            return false;
        }
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(module.code().getBytes(StandardCharsets.UTF_8));
            return SOURCE_SHA256.equals(HexFormat.of().formatHex(hash));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    public static boolean isPinnedHost(CarpetScriptHost host) {
        return host != null && isPinnedModule(host.main);
    }

    public static boolean deferStartup(CarpetScriptHost host, FunctionValue function) {
        if (!CheckpointRestart.isRestoringFzsdScore(host.scriptServer().server)
                || !isPinnedHost(host) || !START.equals(function.getString())) {
            return false;
        }
        ((HostState) host).roe$deferFzsdStart(true);
        return true;
    }

    public static boolean suppressActorCallback(CarpetEventServer.Callback callback) {
        if (!APP.equals(callback.host) || !ACTOR_CALLBACKS.contains(callback.function.getString())
                || !CheckpointRestart.isRestoringFzsdScore(callback.scriptServer.server)) {
            return false;
        }
        var host = callback.scriptServer.modules.get(APP);
        return host != null && host instanceof HostState state
                && state.roe$fzsdDefinitions().get(callback.function.getString()) == callback.function;
    }

    public static CompoundTag capture(MinecraftServer server, long deadline) throws IOException {
        var live = live(server, false);
        int due = inspectQueue(live, true, deadline);
        var globals = new CompoundTag();
        var context = consoleContext(live.host);
        var budget = new Budget(deadline);
        for (String name : GLOBALS) {
            Value value = live.data.globalVariables.get(name).evalValue(context);
            requireGlobalShape(name, value);
            globals.put(name, encode(value, budget, 0));
        }
        var state = new CompoundTag();
        state.putString("source", SOURCE_SHA256);
        state.putInt("refresh_in", due);
        state.put("globals", globals);
        return state;
    }

    public static byte[] teamCacheJson(MinecraftServer server, long deadline) throws IOException {
        var live = live(server, false);
        inspectQueue(live, false, deadline);
        Value cache = live.data.globalVariables.get(CACHE).evalValue(consoleContext(live.host));
        requireGlobalShape(CACHE, cache);
        encode(cache, new Budget(deadline), 0);
        byte[] json = cache.toJson().toString().getBytes(StandardCharsets.UTF_8);
        if (json.length > MAX_BYTES) {
            throw new IOException("The fzsd_score team cache exceeded its size limit");
        }
        return json;
    }

    public static void validate(CompoundTag saved) throws IOException {
        decodeSnapshot(saved);
    }

    public static void restore(MinecraftServer server, CompoundTag saved) throws IOException {
        var decoded = decodeSnapshot(saved);
        var live = live(server, true);
        CompoundTag previous = live.state.roe$fzsdRestoredState();
        if (previous != null) {
            if (!previous.equals(saved)) {
                throw new IOException("A different fzsd_score continuation is already installed");
            }
            return;
        }
        if (!live.state.roe$fzsdStartDeferred() || !live.script.events.scheduledCalls.isEmpty()) {
            throw new IOException("The fzsd_score startup was not deferred or its native queue has already run");
        }
        var context = consoleContext(live.host);
        for (String name : CONSTANTS) {
            if (!decoded.values.get(name).equals(live.data.globalVariables.get(name).evalValue(context))) {
                throw new IOException("The fzsd_score compiled constant does not match: " + name);
            }
        }
        var copy = saved.copy();
        var refresh = new CarpetEventServer.ScheduledCall(context, live.host.getFunction(REFRESH), List.of(), decoded.due);
        live.data.globalVariables.put(CONFIG, (c, t) -> decoded.values.get(CONFIG));
        live.data.globalVariables.put(CACHE, (c, t) -> decoded.values.get(CACHE));
        live.script.events.scheduledCalls.add(refresh);
        live.state.roe$setFzsdRestoredState(copy);
        live.state.roe$deferFzsdStart(false);
    }

    public static void resumeNormallyAfterCancel(MinecraftServer server) throws IOException {
        if (!isLoaded(server)) {
            return;
        }
        var host = CarpetServer.scriptServer.modules.get(APP);
        if (!(host instanceof HostState state) || !state.roe$fzsdStartDeferred()) {
            return;
        }
        var live = live(server, true);
        live.state.roe$deferFzsdStart(false);
        live.host.callNow(live.host.getFunction(START), List.of());
        live(server, false);
    }

    private record Live(CarpetScriptServer script, CarpetScriptHost host, ScriptHost.ModuleData data, HostState state) {}

    private static Live live(MinecraftServer server, boolean restoring) throws IOException {
        var script = CarpetServer.scriptServer;
        if (!server.isSameThread() || script == null || script.server != server || script.stopAll
                || script.tickDepth != 0 || script.events == null || !script.events.customEvents.isEmpty()
                || !script.modules.keySet().equals(Set.of(APP))) {
            throw new IOException("The Scarpet VM is outside the reviewed fzsd_score configuration");
        }
        var host = script.modules.get(APP);
        if (!isPinnedHost(host) || !(host instanceof HostState state) || host.isPerUser() || host.user != null
                || host.taskCount() != 0 || !host.getUserList().isEmpty()
                || host.loadOverrides != Expression.LoadOverride.DEFAULT
                || state.roe$fzsdDiskState() != null || state.roe$fzsdSaveTimeout() != 0
                || !((Object) host instanceof CarpetWorldFiles.ScriptHostAccess access)) {
            throw new IOException("The fzsd_score host carries unsupported runtime state");
        }
        var modules = access.roe$moduleData();
        var data = modules.get(host.main);
        if (modules.size() != 1 || data == null || !data.functionImports.isEmpty()
                || !data.globalsImports.isEmpty() || !data.futureImports.isEmpty()) {
            throw new IOException("The fzsd_score host has unknown modules or imports");
        }
        Set<String> expected = restoring && state.roe$fzsdRestoredState() == null ? Set.copyOf(CONSTANTS) : GLOBALS;
        var definitions = state.roe$fzsdDefinitions();
        if (!data.globalVariables.keySet().equals(expected) || definitions == null
                || definitions.isEmpty() || !data.globalFunctions.keySet().equals(definitions.keySet())
                || !definitions.containsKey(REFRESH) || !definitions.containsKey(START)) {
            throw new IOException("The fzsd_score host has unknown functions or globals");
        }
        for (var entry : definitions.entrySet()) {
            if (data.globalFunctions.get(entry.getKey()) != entry.getValue()) {
                throw new IOException("The fzsd_score function was changed: " + entry.getKey());
            }
        }
        verifyEvents(script, host);
        return new Live(script, host, data, state);
    }

    private static void verifyEvents(CarpetScriptServer script, CarpetScriptHost host) throws IOException {
        var required = new HashSet<>(ACTOR_CALLBACKS);
        if (host.getFunction("__on_player_command") != null) {
            required.add("__on_player_command");
        }
        for (var event : CarpetEventServer.Event.getAllEvents(script, e -> !e.handler.inspectCurrentCalls().isEmpty())) {
            var expected = "__on_" + event.name;
            var callbacks = event.handler.inspectCurrentCalls();
            if (!required.remove(expected) || callbacks.size() != 1) {
                throw new IOException("Unknown or duplicate Scarpet callback for " + event.name);
            }
            var callback = callbacks.getFirst();
            if (!APP.equals(callback.host) || callback.scriptServer != script || callback.optionalTarget != null
                    || callback.function != host.getFunction(expected) || !callback.parametrizedArgs.isEmpty()) {
                throw new IOException("Unreviewed fzsd_score callback for " + event.name);
            }
        }
        if (!required.isEmpty()) {
            throw new IOException("The fzsd_score callback registrations are incomplete");
        }
    }

    private static int inspectQueue(Live live, boolean checkpoint, long deadline) throws IOException {
        var queue = live.script.events.scheduledCalls;
        if (queue.size() > MAX_QUEUE) {
            throw new IOException("The fzsd_score native queue exceeded its limit");
        }
        int due = 0;
        boolean pending = false;
        for (var call : queue) {
            NativeCutDeadline.require(deadline, "fzsd_score queue");
            if (!APP.equals(call.host) || call.scriptServer != live.script || call.optionalTarget != null
                    || !((Object) call instanceof ScheduledContext access) || access.roe$fzsdContext().host != live.host
                    || call.function != live.host.getFunction(call.function.getString())) {
                throw new IOException("Unknown Scarpet scheduled call");
            }
            String name = call.function.getString();
            var context = access.roe$fzsdContext();
            if (REFRESH.equals(name) && call.parametrizedArgs.isEmpty() && due == 0
                    && call.dueTime >= 1 && call.dueTime <= PERIOD && BlockPos.ZERO.equals(context.origin())
                    && context.source().getServer() == live.script.server && context.source().getEntity() == null
                    && context.source().getLevel() == live.script.server.overworld()) {
                due = (int) call.dueTime;
                continue;
            }
            boolean transientCall = call.dueTime == 1 && ((RESTORE_PENDING.equals(name) && call.parametrizedArgs.isEmpty())
                    || (SYNC_PLAYER.equals(name) && call.parametrizedArgs.size() == 1
                        && call.parametrizedArgs.getFirst() instanceof StringValue));
            if (!transientCall) {
                throw new IOException("Unknown, duplicate, or wrong-phase fzsd_score scheduled call: " + name);
            }
            pending = true;
        }
        if (due == 0) {
            throw new IOException("The fzsd_score recurring refresh is missing");
        }
        if (pending && checkpoint) {
            throw new PendingCallbacks();
        }
        return due;
    }

    private static CarpetContext consoleContext(CarpetScriptHost host) {
        return new CarpetContext(host, host.scriptServer().server.createCommandSourceStack());
    }

    private record Decoded(int due, Map<String, Value> values) {}

    private static Decoded decodeSnapshot(CompoundTag saved) throws IOException {
        if (saved == null || !saved.keySet().equals(Set.of("source", "refresh_in", "globals"))
                || !SOURCE_SHA256.equals(saved.getStringOr("source", ""))
                || !(saved.get("refresh_in") instanceof net.minecraft.nbt.IntTag)) {
            throw new IOException("Invalid fzsd_score continuation");
        }
        int due = saved.getIntOr("refresh_in", -1);
        var globals = saved.getCompoundOrEmpty("globals");
        if (due < 1 || due > PERIOD || !globals.keySet().equals(GLOBALS)) {
            throw new IOException("Invalid fzsd_score phase or global inventory");
        }
        var budget = new Budget(Long.MAX_VALUE);
        var values = new LinkedHashMap<String, Value>();
        for (String name : GLOBALS) {
            Value value = decode(globals.get(name), budget, 0);
            requireGlobalShape(name, value);
            values.put(name, value);
        }
        return new Decoded(due, values);
    }

    private static void requireGlobalShape(String name, Value value) throws IOException {
        boolean valid = switch (name) {
            case "global_app_name" -> value instanceof StringValue && APP.equals(value.getString());
            case "global_app_version", "global_carpet_version" -> value instanceof StringValue;
            case "global_current_scoreboard_list" -> value instanceof ListValue list
                    && list.getItems().stream().allMatch(StringValue.class::isInstance);
            case "global_generals_old", "global_current_generals" -> value instanceof MapValue map
                    && map.getMap().values().stream().allMatch(StringValue.class::isInstance);
            case CONFIG -> value instanceof MapValue;
            case CACHE -> value instanceof MapValue map
                    && map.getMap().values().stream().allMatch(v -> v == Value.NULL || v instanceof StringValue);
            default -> false;
        };
        if (!valid) {
            throw new IOException("Unsupported fzsd_score global: " + name);
        }
    }

    private static Tag encode(Value value, Budget budget, int depth) throws IOException {
        budget.node(depth);
        if (value == Value.NULL) {
            return new CompoundTag();
        }
        if (value.getClass() == StringValue.class) {
            budget.string(value.getString());
            return StringTag.valueOf(value.getString());
        }
        if (value.getClass() == BooleanValue.class) {
            return ByteTag.valueOf(value.getBoolean());
        }
        if (value.getClass() == NumericValue.class && value instanceof NumericRepresentation representation) {
            Long integer = representation.roe$fzsdLongValue();
            if (integer != null) {
                return LongTag.valueOf(integer);
            }
            double number = value.readDoubleNumber();
            if (Double.isFinite(number)) {
                return DoubleTag.valueOf(number);
            }
        }
        if (value.getClass() == ListValue.class && value instanceof ListValue list) {
            var elements = new ListTag();
            for (Value item : list.getItems()) {
                CompoundTag element = new CompoundTag();
                element.put("value", encode(item, budget, depth + 1));
                elements.add(element);
            }
            var result = new CompoundTag();
            result.put("list", elements);
            return result;
        }
        if (value.getClass() == MapValue.class && value instanceof MapValue map) {
            var elements = new ListTag();
            for (var entry : map.getMap().entrySet()) {
                if (entry.getKey().getClass() != StringValue.class) {
                    throw new IOException("A fzsd_score global contains a non-string map key");
                }
                String key = entry.getKey().getString();
                budget.string(key);
                var pair = new CompoundTag();
                pair.putString("key", key);
                pair.put("value", encode(entry.getValue(), budget, depth + 1));
                elements.add(pair);
            }
            var result = new CompoundTag();
            result.put("map", elements);
            return result;
        }
        throw new IOException("A fzsd_score global contains an unsupported Scarpet value");
    }

    private static Value decode(Tag tag, Budget budget, int depth) throws IOException {
        budget.node(depth);
        if (tag instanceof StringTag text) {
            budget.string(text.value());
            return StringValue.of(text.value());
        }
        if (tag instanceof ByteTag bool && (bool.value() == 0 || bool.value() == 1)) {
            return BooleanValue.of(bool.value() == 1);
        }
        if (tag instanceof LongTag number) {
            return new NumericValue(number.value());
        }
        if (tag instanceof DoubleTag number && Double.isFinite(number.value())) {
            return new NumericValue(number.value());
        }
        if (tag instanceof CompoundTag group) {
            if (group.isEmpty()) {
                return Value.NULL;
            }
            if (group.keySet().equals(Set.of("list")) && group.get("list") instanceof ListTag list) {
                var values = new ArrayList<Value>();
                for (Tag element : list) {
                    if (!(element instanceof CompoundTag pair) || !pair.keySet().equals(Set.of("value"))) {
                        throw new IOException("Invalid fzsd_score list element");
                    }
                    values.add(decode(pair.get("value"), budget, depth + 1));
                }
                return ListValue.wrap(values);
            }
            if (group.keySet().equals(Set.of("map")) && group.get("map") instanceof ListTag list) {
                var values = new LinkedHashMap<Value, Value>();
                for (Tag element : list) {
                    if (!(element instanceof CompoundTag pair) || !pair.keySet().equals(Set.of("key", "value"))
                            || !(pair.get("key") instanceof StringTag key)) {
                        throw new IOException("Invalid fzsd_score map entry");
                    }
                    budget.string(key.value());
                    if (values.putIfAbsent(StringValue.of(key.value()), decode(pair.get("value"), budget, depth + 1)) != null) {
                        throw new IOException("Duplicate fzsd_score map entry");
                    }
                }
                return MapValue.wrap(values);
            }
        }
        throw new IOException("Invalid fzsd_score Scarpet value");
    }

    private static final class Budget {
        private final long deadline;
        private int nodes;
        private int bytes;

        private Budget(long deadline) {
            this.deadline = deadline;
        }

        private void node(int depth) throws IOException {
            NativeCutDeadline.require(deadline, "fzsd_score value");
            bytes += 24;
            if (++nodes > MAX_NODES || depth > MAX_VALUE_DEPTH || bytes > MAX_BYTES) {
                throw new IOException("fzsd_score state exceeded its native capture budget");
            }
        }

        private void string(String value) throws IOException {
            if (value.length() > MAX_STRING_BYTES) {
                throw new IOException("fzsd_score string exceeded its limit");
            }
            int length = value.getBytes(StandardCharsets.UTF_8).length;
            bytes += length;
            if (length > MAX_STRING_BYTES || bytes > MAX_BYTES) {
                throw new IOException("fzsd_score string exceeded its capture budget");
            }
        }
    }
}
