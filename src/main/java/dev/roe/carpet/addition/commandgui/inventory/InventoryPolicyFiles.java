package dev.roe.carpet.addition.commandgui.inventory;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import com.google.gson.Strictness;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import java.io.IOException;
import java.io.InputStream;
import java.io.StringReader;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;

final class InventoryPolicyFiles {
    static final int MAX_BLOCKED_NAMES = 4096;
    static final int MAX_CONFIG_BYTES = 1024 * 1024;
    static final int MAX_ROSTER_BYTES = 4 * 1024 * 1024;
    private static final Gson JSON = new GsonBuilder().setPrettyPrinting().create();

    record Config(boolean allowNonOp, InventoryPolicy.Timing timing, Map<UUID, String> imports,
                  Set<UUID> viewers, JsonObject document) {
        static Config defaults(boolean allowNonOp) {
            var timing = new InventoryPolicy.Timing(10, 20, 60, 300, 2);
            var document = new JsonObject();
            document.addProperty("allowNonOp", allowNonOp);
            document.addProperty("mergeTicks", timing.mergeTicks());
            document.addProperty("fingerprintTicks", timing.fingerprintTicks());
            document.addProperty("offlineScanSeconds", timing.offlineScanSeconds());
            document.addProperty("consistencySeconds", timing.consistencySeconds());
            document.addProperty("offlineApplyPerTick", timing.offlineApplyPerTick());
            document.add("botAccounts", new JsonObject());
            document.add("allowedViewers", new JsonArray());
            return new Config(allowNonOp, timing, Map.of(), Set.of(), document);
        }

        Config withImports(Map<UUID, String> next) {
            JsonObject changed = document.deepCopy();
            changed.add("botAccounts", encodeBots(next));
            return new Config(allowNonOp, timing, Map.copyOf(next), viewers, changed);
        }
    }

    record Roster(Map<UUID, String> bots, Set<UUID> realAccounts) {}

    private InventoryPolicyFiles() {}

    static Config loadConfig(Path file) throws IOException {
        if (absent(file)) {
            Config defaults = Config.defaults(true);
            writeConfig(file, defaults);
            return defaults;
        }
        JsonObject document = object(read(file, MAX_CONFIG_BYTES));
        JsonElement access = document.get("allowNonOp");
        if (access != null && (!(access instanceof JsonPrimitive value) || !value.isBoolean())) {
            throw new IOException("allowNonOp must be a boolean");
        }
        var timing = new InventoryPolicy.Timing(
                integer(document, "mergeTicks", 10, 2, 200),
                integer(document, "fingerprintTicks", 20, 10, 1200),
                integer(document, "offlineScanSeconds", 60, 10, 3600),
                integer(document, "consistencySeconds", 300, 60, 86400),
                integer(document, "offlineApplyPerTick", 2, 1, 32));
        Map<UUID, String> imports = readBots(document, "botAccounts");
        if (imports.values().stream().anyMatch(name -> !InventoryPolicy.validName(name))) {
            throw new IOException("Invalid exact game ID in inventory policy");
        }
        return new Config(access == null || access.getAsBoolean(), timing,
                Map.copyOf(imports),
                Set.copyOf(readAccounts(document, "allowedViewers")), document);
    }

    static void writeConfig(Path file, Config config) throws IOException {
        replace(file, config.document(), MAX_CONFIG_BYTES);
    }

    static Roster readRoster(String text) throws IOException {
        JsonObject document = object(text);
        Set<UUID> real = readAccounts(document, "humans");
        Map<UUID, String> bots = readBots(document, "bots");
        real.forEach(bots::remove);
        return new Roster(bots, real);
    }

    static String rosterJson(Map<UUID, String> bots, Set<UUID> realAccounts) {
        JsonObject root = new JsonObject();
        root.add("bots", encodeBots(bots));
        JsonArray real = new JsonArray();
        new TreeSet<>(realAccounts).forEach(id -> real.add(id.toString()));
        root.add("humans", real);
        return serialize(root);
    }

    static Set<String> loadBlacklist(Path file) throws IOException {
        if (absent(file)) {
            writeBlacklist(file, Set.of());
            return Set.of();
        }
        JsonObject root = object(read(file, MAX_CONFIG_BYTES));
        if (!(root.get("version") instanceof JsonPrimitive version) || !version.isNumber()
                || !version.getAsString().equals("1")) {
            throw new IOException("Unsupported supply blacklist version");
        }
        if (!(root.get("gameIds") instanceof JsonArray names) || names.size() > MAX_BLOCKED_NAMES) {
            throw new IOException("Invalid supply blacklist gameIds array");
        }
        Set<String> result = new TreeSet<>();
        for (JsonElement name : names) {
            result.add(gameId(name));
        }
        return Set.copyOf(result);
    }

    static void writeBlacklist(Path file, Set<String> names) throws IOException {
        if (names.size() > MAX_BLOCKED_NAMES) {
            throw new IOException("Supply blacklist is full");
        }
        JsonObject root = new JsonObject();
        root.addProperty("version", 1);
        JsonArray ids = new JsonArray();
        names.stream().sorted().forEach(ids::add);
        root.add("gameIds", ids);
        replace(file, root, MAX_CONFIG_BYTES);
    }

    static boolean absent(Path file) {
        return Files.notExists(file, LinkOption.NOFOLLOW_LINKS);
    }

    static String read(Path file, int limit) throws IOException {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Expected a regular file: " + file.getFileName());
        }
        try (InputStream source = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            byte[] bytes = source.readNBytes(limit + 1);
            if (bytes.length > limit) {
                throw new IOException("File exceeds the configured limit: " + file.getFileName());
            }
            return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
        }
    }

    static byte[] limitUtf8(String content, int limit) throws IOException {
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > limit) {
            throw new IOException("Inventory policy file exceeds its size limit");
        }
        return bytes;
    }

    static void ensureDirectory(Path folder) throws IOException {
        Files.createDirectories(folder);
        if (!Files.isDirectory(folder, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Inventory policy folder is not a regular directory");
        }
    }

    static void moveIntoPlace(Path pending, Path destination) throws IOException {
        try {
            Files.move(pending, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException ignored) {
            Files.move(pending, destination, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static int integer(JsonObject document, String key, int fallback, int min, int max) throws IOException {
        JsonElement value = document.get(key);
        if (value == null) {
            return fallback;
        }
        if (!(value instanceof JsonPrimitive literal) || !literal.isNumber()) {
            throw new IOException(key + " must be an integer");
        }
        try {
            return Math.clamp(literal.getAsBigDecimal().intValueExact(), min, max);
        } catch (ArithmeticException | NumberFormatException malformed) {
            throw new IOException(key + " must be an integer", malformed);
        }
    }

    private static Map<UUID, String> readBots(JsonObject root, String key) throws IOException {
        JsonElement value = root.get(key);
        var result = new HashMap<UUID, String>();
        if (value == null) {
            return result;
        }
        if (!(value instanceof JsonObject entries)) {
            throw new IOException(key + " must be an object");
        }
        for (var entry : entries.entrySet()) {
            if (!(entry.getValue() instanceof JsonPrimitive text) || !text.isString()) {
                throw new IOException(key + " must map account UUIDs to names");
            }
            result.put(uuid(entry.getKey()), text.getAsString());
        }
        return result;
    }

    private static Set<UUID> readAccounts(JsonObject root, String key) throws IOException {
        JsonElement value = root.get(key);
        var result = new HashSet<UUID>();
        if (value == null) {
            return result;
        }
        if (!(value instanceof JsonArray entries)) {
            throw new IOException(key + " must be an array");
        }
        for (JsonElement record : entries) {
            if (!(record instanceof JsonPrimitive literal) || !literal.isString()) {
                throw new IOException("Invalid account UUID in " + key);
            }
            result.add(uuid(literal.getAsString()));
        }
        return result;
    }

    private static UUID uuid(String text) throws IOException {
        try {
            UUID uuid = UUID.fromString(text);
            if (uuid.toString().equalsIgnoreCase(text)) {
                return uuid;
            }
        } catch (IllegalArgumentException ignored) {
            // Reject truncated UUIDs accepted by UUID.fromString as well as invalid characters.
        }
        throw new IOException("Invalid account UUID in inventory policy");
    }

    private static String gameId(JsonElement value) throws IOException {
        if (value instanceof JsonPrimitive text && text.isString() && InventoryPolicy.validName(text.getAsString())) {
            return text.getAsString();
        }
        throw new IOException("Invalid exact game ID in inventory policy");
    }

    private static JsonObject encodeBots(Map<UUID, String> bots) {
        JsonObject root = new JsonObject();
        new TreeMap<>(bots).forEach((id, name) -> root.addProperty(id.toString(), name));
        return root;
    }

    private static JsonObject object(String text) throws IOException {
        try (var reader = new JsonReader(new StringReader(text))) {
            reader.setStrictness(Strictness.STRICT);
            if (JsonParser.parseReader(reader) instanceof JsonObject object && reader.peek() == JsonToken.END_DOCUMENT) {
                return object;
            }
        } catch (RuntimeException malformed) {
            throw new IOException("Malformed inventory policy JSON", malformed);
        }
        throw new IOException("Inventory policy must be a JSON object");
    }

    private static void replace(Path file, JsonObject payload, int limit) throws IOException {
        byte[] content = limitUtf8(serialize(payload), limit);
        ensureDirectory(file.getParent());
        if (!absent(file) && !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Inventory policy destination is not a regular file");
        }
        Path temporary = Files.createTempFile(file.getParent(), file.getFileName().toString(), ".tmp");
        try {
            Files.write(temporary, content, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
            moveIntoPlace(temporary, file);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private static String serialize(JsonElement value) {
        return JSON.toJson(value) + '\n';
    }
}
