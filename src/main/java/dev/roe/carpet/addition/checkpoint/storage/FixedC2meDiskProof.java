package dev.roe.carpet.addition.checkpoint.storage;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.storage.RegionFileVersion;

/** A compact witness for the actual compressed format and body emitted by the pinned native writer. */
record FixedC2meDiskProof(Path region, int format, int bodySize, byte[] bodyDigest) {
    private static final int SECTOR = 4096;
    private static final int HEADER = 5;
    private static final int EXTERNAL_THRESHOLD = SECTOR * 255;
    private static final long MAX_DECODED = 16L * 1024 * 1024;

    static FixedC2meDiskProof fromNative(Path region, ByteBuffer nativeRecord) throws IOException {
        var bytes = nativeRecord.asReadOnlyBuffer();
        bytes.position(0);
        if (bytes.remaining() <= HEADER || bytes.remaining() > EXTERNAL_THRESHOLD) {
            throw new IOException("Native terrain record cannot be certified inside its MCA file");
        }
        int length = bytes.getInt();
        int format = Byte.toUnsignedInt(bytes.get());
        int bodySize = bytes.remaining();
        if (length != 1 + bodySize || RegionFileVersion.fromId(format) == null) {
            throw new IOException("Unsupported native terrain record format");
        }
        return new FixedC2meDiskProof(region, format, bodySize, digest(bytes));
    }

    CompoundTag read(ChunkPos pos) throws IOException {
        try (var file = FileChannel.open(region, StandardOpenOption.READ)) {
            long index = 4L * (pos.getRegionLocalX() + 32 * pos.getRegionLocalZ());
            int entry = read(file, index, Integer.BYTES).getInt();
            int sectors = entry & 255;
            int offset = entry >>> 8;
            if (offset < 2 || sectors == 0 || bodySize + HEADER > sectors * SECTOR) {
                throw new IOException("Native terrain sector changed before readback at " + pos);
            }
            var header = read(file, (long) offset * SECTOR, HEADER);
            if (header.getInt() != bodySize + 1 || Byte.toUnsignedInt(header.get()) != format) {
                throw new IOException("Native terrain record header changed before readback at " + pos);
            }
            var body = read(file, (long) offset * SECTOR + HEADER, bodySize);
            if (!MessageDigest.isEqual(bodyDigest, digest(body.asReadOnlyBuffer()))) {
                throw new IOException("Native terrain record changed before readback at " + pos);
            }
            var codec = RegionFileVersion.fromId(format);
            try (var stream = new DataInputStream(codec.wrap(new ByteArrayInputStream(body.array())))) {
                var tag = NbtIo.read(stream, NbtAccounter.create(MAX_DECODED));
                if (stream.read() != -1 || tag.getIntOr("xPos", Integer.MIN_VALUE) != pos.x()
                        || tag.getIntOr("zPos", Integer.MIN_VALUE) != pos.z()) {
                    throw new IOException("Native terrain payload differs from the requested slot " + pos);
                }
                return tag;
            }
        }
    }

    private static ByteBuffer read(FileChannel file, long offset, int size) throws IOException {
        var bytes = ByteBuffer.allocate(size);
        while (bytes.hasRemaining()) {
            if (file.read(bytes, offset + bytes.position()) <= 0) {
                throw new EOFException("Incomplete native terrain record");
            }
        }
        return bytes.flip();
    }

    private static byte[] digest(ByteBuffer bytes) {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            digest.update(bytes);
            return digest.digest();
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("Missing SHA-256", impossible);
        }
    }

    /** Exact identities without keeping discarded native payloads or stages alive. */
    static final class NativeIdentities<V> {
        private final ReferenceQueue<Object> collected = new ReferenceQueue<>();
        private final HashMap<Identity, V> entries = new HashMap<>();

        synchronized boolean put(Object identity, V value, int maximum) {
            reap();
            if (entries.size() >= maximum) {
                return false;
            }
            return entries.putIfAbsent(new Identity(identity, collected), value) == null;
        }

        synchronized V take(Object identity) {
            reap();
            return entries.remove(new Identity(identity, null));
        }

        private void reap() {
            while (true) {
                var expired = collected.poll();
                if (expired == null) {
                    return;
                }
                entries.remove(expired);
            }
        }

        private static final class Identity extends WeakReference<Object> {
            private final int hash;

            Identity(Object source, ReferenceQueue<Object> collected) {
                super(source, collected);
                hash = System.identityHashCode(source);
            }

            @Override
            public int hashCode() {
                return hash;
            }

            @Override
            public boolean equals(Object other) {
                Object source = get();
                return this == other || source != null && other instanceof Identity reference && source == reference.get();
            }
        }
    }
}
