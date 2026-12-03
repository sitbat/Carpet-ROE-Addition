package dev.roe.carpet.addition.checkpoint.storage;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.storage.LevelResource;

/** On the cut, exposes the last native committed ORG world rules bytes. */
public final class OrgWorldRules {
    public static final Path FILE = Path.of("config", "carpet-org-addition", "rules.json");
    private static final int LIMIT = 65_536;
    private static final ThreadLocal<Trial> trialOnThread = new ThreadLocal<>();
    private static MinecraftServer server;
    private static Path path;
    private static byte[] committed;
    private static boolean proven;
    private static boolean unsafe;
    private static boolean invalidRuleValue;
    private static int operations;
    private static String failure = "native rule config has not loaded";

    private OrgWorldRules() {}

    public static synchronized void bind(MinecraftServer current, File file) {
        if (!current.isDedicatedServer()) {
            return;
        }
        if (current != server) {
            server = current;
            path = absolute(current.getWorldPath(LevelResource.ROOT).resolve(FILE));
            committed = null;
            proven = false;
            failure = "native rule config has not loaded";
            unsafe = false;
            invalidRuleValue = false;
            operations = 0;
        }
        if (!current.isSameThread() || !path.equals(absolute(file.toPath()))) {
            unsafe = true;
            failure = "native rule owner thread or path differs";
        }
    }

    public static synchronized Trial begin(File file, boolean read) {
        if (path == null || !path.equals(absolute(file.toPath()))) {
            return null;
        }
        if (!server.isSameThread() || trialOnThread.get() != null) {
            unsafe = true;
            failure = "native rule transaction ran outside its owner";
            return null;
        }
        proven = false;
        committed = null;
        failure = read ? "native rule read did not commit" : "native rule write did not commit";
        operations++;
        Trial trial = new Trial(file.toPath(), read);
        trialOnThread.set(trial);
        return trial;
    }

    public static synchronized void finish(Trial trial, boolean completed) {
        if (trial == null) {
            return;
        }
        if (trialOnThread.get() != trial) {
            unsafe = true;
            failure = "native rule transaction scope differs";
            return;
        }
        trialOnThread.remove();
        operations--;
        if (completed && !trial.failed && trial.observed) {
            proven = true;
            committed = trial.bytes;
        }
    }

    public static void rejectRead() {
        Trial trial = trialOnThread.get();
        if (trial != null && trial.read) {
            trial.failed = true;
        }
    }

    public static void proveAbsence(File file) {
        Trial trial = matchingTrial(file, true);
        if (trial != null && Files.notExists(trial.path, LinkOption.NOFOLLOW_LINKS)) {
            trial.observed = true;
        }
    }

    /** Supplies the bytes to the original ORG Gson parser. An unproven path uses the original reader. */
    public static BufferedReader nativeRuleReader(File file) {
        Trial trial = matchingTrial(file, true);
        if (trial == null || !Files.isRegularFile(trial.path, LinkOption.NOFOLLOW_LINKS)) {
            return null;
        }
        try (var input = Files.newInputStream(trial.path, LinkOption.NOFOLLOW_LINKS)) {
            byte[] bytes = input.readNBytes(LIMIT + 1);
            if (bytes.length > LIMIT) {
                return null;
            }
            trial.bytes = bytes;
            trial.observed = true;
            return new BufferedReader(new InputStreamReader(
                    new ByteArrayInputStream(bytes), StandardCharsets.UTF_8.newDecoder()));
        } catch (IOException unverified) {
            trial.failed = true;
            return null;
        }
    }

    public static void beforeNativeWrite(File file, String text, Charset charset) {
        Trial trial = matchingTrial(file, false);
        if (trial == null || text.length() > LIMIT || !StandardCharsets.UTF_8.equals(charset)) {
            return;
        }
        byte[] bytes = text.getBytes(charset);
        if (bytes.length <= LIMIT) {
            trial.bytes = bytes;
            trial.observed = true;
        }
    }

    public static synchronized void invalidRuleValue() {
        invalidRuleValue = true;
    }

    public static synchronized void revalidatingRuleValues() {
        invalidRuleValue = false;
    }

    /** Null denotes native-confirmed absence. Call on the server thread. */
    public static synchronized byte[] capture(MinecraftServer current) throws IOException {
        if (invalidRuleValue) {
            throw new IOException("ORG " + FILE + ": ORG could not apply a persisted rule value");
        }
        if (current != server || unsafe || !current.isSameThread() || operations != 0 || !proven) {
            throw new IOException("ORG " + FILE + ": " + failure);
        }
        return committed == null ? null : committed.clone();
    }

    private static Trial matchingTrial(File file, boolean read) {
        Trial trial = trialOnThread.get();
        if (trial == null || trial.read != read || !absolute(file.toPath()).equals(absolute(trial.path))) {
            return null;
        }
        return trial;
    }

    private static Path absolute(Path path) {
        return path.toAbsolutePath().normalize();
    }

    public static final class Trial {
        private final Path path;
        private final boolean read;
        private boolean observed;
        private boolean failed;
        private byte[] bytes;

        private Trial(Path path, boolean read) {
            this.path = path;
            this.read = read;
        }
    }
}
