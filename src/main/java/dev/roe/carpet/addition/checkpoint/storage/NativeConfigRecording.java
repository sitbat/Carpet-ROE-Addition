package dev.roe.carpet.addition.checkpoint.storage;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.ByteArrayOutputStream;
import java.io.FilterInputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.OpenOption;
import java.nio.file.Path;

/** Record the bytes that passed through the native operation without rereading a changing pathname. */
public final class NativeConfigRecording {
    public static final int MAX_FILE_BYTES = 1024 * 1024;
    private ByteArrayOutputStream bytes = new ByteArrayOutputStream();

    public BufferedReader openReader(Path path) throws IOException {
        var source = new FilterInputStream(Files.newInputStream(path)) {
            @Override
            public int read() throws IOException {
                int value = in.read();
                if (value >= 0 && reserve(1)) {
                    bytes.write(value);
                }
                return value;
            }

            @Override
            public int read(byte[] buffer, int offset, int count) throws IOException {
                int read = in.read(buffer, offset, count);
                if (read > 0 && reserve(read)) {
                    bytes.write(buffer, offset, read);
                }
                return read;
            }
        };
        return new BufferedReader(new InputStreamReader(source, StandardCharsets.UTF_8.newDecoder()));
    }

    public BufferedWriter openWriter(Path path, OpenOption[] options) throws IOException {
        var destination = new FilterOutputStream(Files.newOutputStream(path, options)) {
            @Override
            public void write(int value) throws IOException {
                out.write(value);
                if (reserve(1)) {
                    bytes.write(value);
                }
            }

            @Override
            public void write(byte[] buffer, int offset, int count) throws IOException {
                out.write(buffer, offset, count);
                if (reserve(count)) {
                    bytes.write(buffer, offset, count);
                }
            }
        };
        return new BufferedWriter(new OutputStreamWriter(destination, StandardCharsets.UTF_8.newEncoder()));
    }

    public CarpetWorldFiles.ConfigVersion freeze() {
        return bytes == null ? null : new CarpetWorldFiles.ConfigVersion(bytes.toByteArray());
    }

    private boolean reserve(int count) {
        if (bytes == null || MAX_FILE_BYTES - bytes.size() < count) {
            bytes = null;
            return false;
        }
        return true;
    }
}
