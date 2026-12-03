package dev.roe.carpet.addition.checkpoint.storage;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonIOException;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.function.BooleanSupplier;

/** A freshly produced vanilla JSON tree owned by one immutable journal or cut entry. */
final class CheckpointJsonPayload {
    private static final Gson JSON = new Gson();
    private static final int DEPTH_LIMIT = 64;
    private static final long RETAINED_LIMIT = 8L << 20;

    private final JsonElement value;
    private final long retainedBytes;

    CheckpointJsonPayload(JsonElement value, BooleanSupplier eligible) throws IOException {
        this.value = value;
        var measure = new Measure(eligible);
        measure.visit(value, 0);
        requireEligible(eligible);
        retainedBytes = measure.bytes;
    }

    long retainedBytes() {
        return retainedBytes;
    }

    long write(Path path, long available, BooleanSupplier eligible) throws IOException {
        requireEligible(eligible);
        var output = new BoundedOutput(Files.newOutputStream(path), available, eligible);
        try (var writer = new OutputStreamWriter(output, StandardCharsets.UTF_8)) {
            JSON.toJson(value, writer);
        } catch (JsonIOException error) {
            if (error.getCause() instanceof IOException io) {
                throw io;
            }
            throw error;
        }
        return output.bytes;
    }

    static void requireEligible(BooleanSupplier eligible) throws InterruptedIOException {
        if (!eligible.getAsBoolean()) {
            throw new InterruptedIOException("Auxiliary capture or archive reached its deadline or was cancelled");
        }
    }

    private static final class Measure {
        private final BooleanSupplier eligible;
        private long bytes;
        private int nodes;

        Measure(BooleanSupplier eligible) {
            this.eligible = eligible;
        }

        void visit(JsonElement element, int depth) throws IOException {
            if (depth > DEPTH_LIMIT) {
                throw new IOException("Auxiliary JSON depth exceeded");
            }
            if ((nodes++ & 31) == 0) {
                requireEligible(eligible);
            }
            charge(64); // Tree node, parent slot and structural storage.
            if (element.isJsonObject()) {
                for (var member : element.getAsJsonObject().entrySet()) {
                    charge(48L + member.getKey().length() * 2L);
                    visit(member.getValue(), depth + 1);
                }
            } else if (element.isJsonArray()) {
                for (var child : element.getAsJsonArray()) {
                    visit(child, depth + 1);
                }
            } else if (element.isJsonPrimitive()) {
                var primitive = element.getAsJsonPrimitive();
                if (primitive.isString()) {
                    charge(primitive.getAsString().length() * 2L);
                } else if (primitive.isNumber() && !nativeNumber(primitive.getAsNumber())) {
                    throw new IOException("Auxiliary JSON contains a non-native number");
                }
            }
        }

        private void charge(long amount) throws IOException {
            bytes += amount;
            if (bytes > RETAINED_LIMIT) {
                throw new IOException("Auxiliary JSON retained data capacity exceeded");
            }
        }

        private static boolean nativeNumber(Number number) {
            return number instanceof Byte || number instanceof Short || number instanceof Integer
                    || number instanceof Long || number instanceof Float || number instanceof Double;
        }
    }

    private static final class BoundedOutput extends FilterOutputStream {
        private final long limit;
        private final BooleanSupplier eligible;
        private long bytes;

        BoundedOutput(OutputStream output, long limit, BooleanSupplier eligible) {
            super(output);
            this.limit = limit;
            this.eligible = eligible;
        }

        @Override
        public void write(int value) throws IOException {
            reserve(1);
            out.write(value);
        }

        @Override
        public void write(byte[] values, int offset, int length) throws IOException {
            reserve(length);
            out.write(values, offset, length);
        }

        private void reserve(int length) throws IOException {
            requireEligible(eligible);
            if (length > limit - bytes) {
                throw new IOException("Auxiliary JSON output byte capacity exceeded");
            }
            bytes += length;
        }
    }
}
