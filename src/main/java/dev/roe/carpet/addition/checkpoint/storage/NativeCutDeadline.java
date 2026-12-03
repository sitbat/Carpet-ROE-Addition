package dev.roe.carpet.addition.checkpoint.storage;

/** Cooperative time check before and after native capture operations on the simulation thread. */
public final class NativeCutDeadline {
    private NativeCutDeadline() {}

    public static void require(long deadline, String phase) {
        if (deadline != Long.MAX_VALUE && System.nanoTime() - deadline >= 0) {
            throw new IllegalStateException("Native capture time budget exceeded during " + phase);
        }
    }
}
