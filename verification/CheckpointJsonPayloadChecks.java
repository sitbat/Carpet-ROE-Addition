package dev.roe.carpet.addition.checkpoint.storage;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;

/** Standalone regression for deferred player JSON formatting and limits. */
public final class CheckpointJsonPayloadChecks {
    private CheckpointJsonPayloadChecks() {}

    public static void main(String[] args) throws IOException {
        Path work = Path.of(args[0]);
        Files.createDirectories(work);
        var array = new JsonArray();
        array.add("雪😀<>&=\t\n");
        array.add(0);
        array.add(true);
        array.add((String) null);
        var tree = new JsonObject();
        tree.add("data", array);
        tree.addProperty("version", 25);
        byte[] reference = new Gson().toJson(tree).getBytes(StandardCharsets.UTF_8);
        var detached = new CheckpointJsonPayload(tree, () -> true);
        Path exact = work.resolve("exact.json");
        verify(detached.write(exact, reference.length, () -> true) == reference.length, "exact byte charge");
        verify(Arrays.equals(reference, Files.readAllBytes(exact)), "old Gson bytes including escaped unicode");
        Path shortFile = work.resolve("limit.json");
        expect(IOException.class, () -> detached.write(shortFile, reference.length - 1, () -> true));
        verify(Files.size(shortFile) <= reference.length - 1, "bounded output");
        expect(InterruptedIOException.class, () -> new CheckpointJsonPayload(tree, () -> false));

        var bigTree = new JsonObject();
        bigTree.addProperty("long", "x".repeat(64 * 1024));
        var big = new CheckpointJsonPayload(bigTree, () -> true);
        var eligibilityChecks = new AtomicInteger();
        Path cancelled = work.resolve("cancelled.json");
        expect(InterruptedIOException.class, () -> big.write(cancelled, 1 << 20,
                () -> eligibilityChecks.incrementAndGet() < 4));
        verify(Files.size(cancelled) > 0 && Files.size(cancelled) < (64 * 1024), "cancelled during streaming");

        var oversized = new JsonObject();
        oversized.addProperty("long", "x".repeat(4 * 1024 * 1024));
        expect(IOException.class, () -> new CheckpointJsonPayload(oversized, () -> true));
        var nested = new JsonArray();
        var tail = nested;
        for (int index = 0; index < 65; index++) {
            var child = new JsonArray();
            tail.add(child);
            tail = child;
        }
        expect(IOException.class, () -> new CheckpointJsonPayload(nested, () -> true));
        System.out.println("deferred JSON: bytes, output limit, capture/stream cancellation, retention and depth passed");
    }

    private static void expect(Class<? extends IOException> expected, IOAction action) throws IOException {
        try {
            action.run();
        } catch (IOException error) {
            if (!expected.isInstance(error)) {
                throw error;
            }
            return;
        }
        throw new AssertionError("Expected " + expected.getSimpleName());
    }

    private static void verify(boolean condition, String description) {
        if (!condition) {
            throw new AssertionError(description);
        }
    }

    @FunctionalInterface
    private interface IOAction {
        void run() throws IOException;
    }
}
