package dev.roe.carpet.addition.commandgui.inventory;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.util.ArrayDeque;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;

final class CommandGuiInventoryLedger {
    private static final int MAX_HISTORY = 512;
    private static final long MAX_HISTORY_WEIGHT = 4L << 20;
    private static final long MAX_INDEX_WEIGHT = 32L << 20;

    record Row(String name, boolean online, long observedAt, CommandGuiInventoryContents.Contents contents) {
        boolean sameInventory(Row other) {
            return other != null && online == other.online && name.equals(other.name)
                    && contents.counts().equals(other.contents.counts())
                    && contents.warnings().equals(other.contents.warnings());
        }
    }

    record Message(JsonObject json, Set<String> newTemplates) {}

    record Snapshot(long revision, Map<UUID, Row> accounts) {}

    private record Edit(long revision, UUID uuid, boolean remove, boolean replace, Map<String, Long> counts, long weight) {}

    private static final class Change {
        private final Map<String, Long> counts = new LinkedHashMap<>();
        private boolean remove;
        private boolean replace;

        void add(Edit edit) {
            if (edit.remove || edit.replace) {
                counts.clear();
            }
            replace = !edit.remove && (replace || remove || edit.replace);
            remove = edit.remove;
            counts.putAll(edit.counts);
        }
    }

    private final Map<UUID, Row> accounts = new LinkedHashMap<>();
    private final ArrayDeque<Edit> history = new ArrayDeque<>();
    private final String epoch = UUID.randomUUID().toString();
    private long revision;
    private long indexWeight;
    private long historyWeight;

    String epoch() {
        return epoch;
    }

    long revision() {
        return revision;
    }

    int size() {
        return accounts.size();
    }

    Collection<UUID> ids() {
        return accounts.keySet();
    }

    Row row(UUID id) {
        return accounts.get(id);
    }

    void set(UUID id, Row replacement) {
        Row old = accounts.get(id);
        if (replacement == null && old == null) {
            return;
        }
        long freed = old == null ? 0 : weight(old);
        if (replacement != null && indexWeight - freed + weight(replacement) > MAX_INDEX_WEIGHT) {
            replacement = new Row(replacement.name, replacement.online, replacement.observedAt,
                    CommandGuiInventoryContents.unavailable("The shared inventory index is at capacity"));
        }
        indexWeight -= freed;
        if (replacement == null) {
            accounts.remove(id);
        } else {
            accounts.put(id, replacement);
            indexWeight += weight(replacement);
            if (replacement.sameInventory(old)) {
                return;
            }
        }
        Map<String, Long> changed = new HashMap<>();
        if (replacement != null) {
            var newer = replacement.contents.counts();
            var older = old == null ? Map.<String, Long>of() : old.contents.counts();
            newer.forEach((key, count) -> {
                if (!count.equals(older.get(key))) {
                    changed.put(key, count);
                }
            });
            older.keySet().forEach(key -> {
                if (!newer.containsKey(key)) {
                    changed.put(key, 0L);
                }
            });
        }
        long estimate = 96 + estimateKeys(changed);
        history.addLast(new Edit(++revision, id, replacement == null, old == null, Map.copyOf(changed), estimate));
        historyWeight += estimate;
        while (history.size() > MAX_HISTORY || historyWeight > MAX_HISTORY_WEIGHT) {
            historyWeight -= history.removeFirst().weight;
        }
    }

    boolean canResume(String era, long cursor) {
        if (!epoch.equals(era) || cursor < 0 || cursor > revision) {
            return false;
        }
        return cursor == revision || !history.isEmpty() && cursor >= history.getFirst().revision - 1;
    }

    Message full(String request, Predicate<String> knows) {
        return full(request, knows, revision, accounts);
    }

    Snapshot snapshot() {
        return new Snapshot(revision, Collections.unmodifiableMap(new LinkedHashMap<>(accounts)));
    }

    Message full(String request, Predicate<String> knows, Snapshot snapshot) {
        return full(request, knows, snapshot.revision, snapshot.accounts);
    }

    private Message full(String request, Predicate<String> knows, long cursor, Map<UUID, Row> rows) {
        var message = new Response("full", request, knows);
        message.json.addProperty("revision", cursor);
        rows.forEach((id, row) -> message.account(id, row, row.contents.counts(), true));
        return message.finish();
    }

    Message delta(String request, long previous, Predicate<String> knows) {
        var message = new Response("delta", request, knows);
        message.json.addProperty("baseRevision", previous);
        var changes = new LinkedHashMap<UUID, Change>();
        history.forEach(update -> {
            if (update.revision > previous) {
                changes.computeIfAbsent(update.uuid, id -> new Change()).add(update);
            }
        });
        changes.forEach((id, change) -> {
            if (change.remove) {
                message.removed.add(id.toString());
            } else {
                Row row = accounts.get(id);
                message.account(id, row, change.replace ? row.contents.counts() : change.counts, change.replace);
            }
        });
        return message.finish();
    }

    Message ack(String request, UUID id, Row row, Predicate<String> knows) {
        var message = new Response("ack", request, knows);
        if (row == null) {
            message.removed.add(id.toString());
        } else {
            message.account(id, row, row.contents.counts(), true);
        }
        return message.finish();
    }

    Message error(String request, String code, String detail) {
        var body = new JsonObject();
        body.addProperty("v", 1);
        body.addProperty("type", "error");
        body.addProperty("id", request);
        body.addProperty("epoch", epoch);
        body.addProperty("code", code);
        body.addProperty("error", detail);
        return new Message(body, Set.of());
    }

    private static long weight(Row row) {
        long estimate = 128 + estimateKeys(row.contents.counts());
        for (String nbt : row.contents.templates().values()) {
            estimate += 2L * nbt.length() + 48;
        }
        return estimate;
    }

    private static long estimateKeys(Map<String, Long> quantities) {
        long estimate = 0;
        for (String key : quantities.keySet()) {
            estimate += 2L * key.length() + 48;
        }
        return estimate;
    }

    private final class Response {
        private final JsonObject json = new JsonObject();
        private final JsonObject rows = new JsonObject();
        private final JsonObject templates = new JsonObject();
        private final JsonArray removed = new JsonArray();
        private final Predicate<String> knows;

        Response(String type, String request, Predicate<String> knows) {
            this.knows = knows;
            json.addProperty("v", 1);
            json.addProperty("type", type);
            json.addProperty("id", request);
            json.addProperty("epoch", epoch);
            json.addProperty("revision", revision);
        }

        void account(UUID id, Row row, Map<String, Long> changed, boolean replace) {
            var fields = new JsonObject();
            var counts = new JsonObject();
            changed.forEach((key, count) -> {
                counts.addProperty(key, Long.toString(count));
                String nbt = row.contents.templates().get(key);
                if (count > 0 && nbt != null && !knows.test(key) && !templates.has(key)) {
                    templates.addProperty(key, nbt);
                }
            });
            fields.addProperty("name", row.name);
            fields.addProperty("online", row.online);
            fields.addProperty("fake", true);
            fields.addProperty("observedAt", row.observedAt);
            fields.addProperty("replace", replace);
            fields.addProperty("complete", row.contents.complete());
            fields.add("counts", counts);
            if (!row.contents.warnings().isEmpty()) {
                var warnings = new JsonArray();
                row.contents.warnings().forEach(warnings::add);
                fields.add("warnings", warnings);
            }
            rows.add(id.toString(), fields);
        }

        Message finish() {
            json.add("records", rows);
            json.add("removed", removed);
            json.add("templates", templates);
            return new Message(json, Set.copyOf(templates.keySet()));
        }
    }
}
