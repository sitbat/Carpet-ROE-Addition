package dev.roe.carpet.addition.checkpoint;

import java.io.IOException;

final class CheckpointBlocker extends IllegalStateException {
    private final String chatMessage;

    CheckpointBlocker(String diagnostic, String chatMessage) {
        this(diagnostic, chatMessage, null);
    }

    CheckpointBlocker(String diagnostic, String chatMessage, Throwable cause) {
        super(diagnostic, cause);
        this.chatMessage = chatMessage;
    }

    String chatMessage() {
        return chatMessage;
    }

    static String chatMessage(Throwable error) {
        return switch (error) {
            case CheckpointBlocker known -> known.chatMessage();
            case Io known -> known.chatMessage;
            default -> null;
        };
    }

    static IllegalStateException forStop(IllegalStateException blocker) {
        if (blocker instanceof CheckpointBlocker) {
            return copyTrace(blocker, new IllegalStateException(blocker.getMessage(), blocker.getCause()));
        }
        return blocker;
    }

    static Exception forLog(Exception error) {
        if (error instanceof Io known) {
            return legacyIo(known);
        }
        return error instanceof CheckpointBlocker known ? forStop(known) : error;
    }

    static IOException legacyIo(IOException error) {
        return copyTrace(error, new IOException(error.getMessage(), error.getCause()));
    }

    private static <T extends Exception> T copyTrace(Exception original, T legacy) {
        // Keep the original diagnostic, type and detection site in the server log.
        legacy.setStackTrace(original.getStackTrace());
        for (Throwable suppressed : original.getSuppressed()) {
            legacy.addSuppressed(suppressed);
        }
        return legacy;
    }

    static final class Io extends IOException {
        private final String chatMessage;

        Io(String diagnostic, String chatMessage) {
            this(diagnostic, chatMessage, null);
        }

        Io(String diagnostic, String chatMessage, Throwable cause) {
            super(diagnostic, cause);
            this.chatMessage = chatMessage;
        }
    }
}
