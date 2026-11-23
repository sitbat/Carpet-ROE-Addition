package dev.roe.carpet.addition.collection;

import com.sun.management.ThreadMXBean;

import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.function.Supplier;

public final class BlockEntityTickerListModelBenchmark {
    private static final int DEFAULT_TICKERS = 8_192;
    private static final int DEFAULT_SAMPLES = 240;
    private static final long SEED = 0x524f45;
    private static final ThreadMXBean ALLOCATIONS = ManagementFactory.getThreadMXBean() instanceof ThreadMXBean bean
            && bean.isThreadAllocatedMemoryEnabled() ? bean : null;

    private BlockEntityTickerListModelBenchmark() {
    }

    public static void main(String[] args) {
        int tickers = args.length >= 1 ? Integer.parseInt(args[0]) : DEFAULT_TICKERS;
        int samples = args.length >= 2 ? Integer.parseInt(args[1]) : DEFAULT_SAMPLES;
        if (tickers < 100 || samples < 20 || args.length > 2) {
            throw new IllegalArgumentException("Usage: [tickers >= 100] [samples >= 20]");
        }
        int warmup = Math.max(500, samples / 2);
        System.out.printf(Locale.ROOT, "Java %s, %,d active tickers, %,d warmup and %,d measured iterations per run%n",
                Runtime.version(), tickers, warmup, samples);
        System.out.println("Standalone list workload. Times are microseconds per iteration.");
        System.out.println("Movement model counts existing references shifted, excluding new appends, nulling and resizing.");
        // Warm both iterator types before either timed comparison sees the shared call sites.
        boolean[][] warmupMasks = removalMasks(tickers, tickers / 100, warmup);
        time(warmupMasks, tickers / 100, warmup, ArrayList::new);
        time(warmupMasks, tickers / 100, warmup, () -> new BlockEntityTickerList<>(() -> true));
        runProfile("stable", tickers, 0, warmup, samples);
        runProfile("sparse removals", tickers, tickers / 100, warmup, samples);
        runProfile("dense removals", tickers, tickers / 4, warmup, samples);
    }

    private static void runProfile(String name, int size, int removals, int warmup, int samples) {
        boolean[][] removalMasks = removalMasks(size, removals, warmup + samples);
        Movement movement = countMovement(removalMasks, warmup);
        System.out.printf(Locale.ROOT, "%n%s: %,d removals/iteration, modeled existing refs moved/iteration: ArrayList %,.0f, gap %,.0f%n",
                name, removals, (double) movement.arrayList() / samples, (double) movement.gapBuffer() / samples);

        for (boolean vanillaFirst : new boolean[]{true, false}) {
            Trial first = vanillaFirst
                    ? time(removalMasks, removals, warmup, ArrayList::new)
                    : time(removalMasks, removals, warmup, () -> new BlockEntityTickerList<>(() -> true));
            Trial second = vanillaFirst
                    ? time(removalMasks, removals, warmup, () -> new BlockEntityTickerList<>(() -> true))
                    : time(removalMasks, removals, warmup, ArrayList::new);
            if (first.checksum() != second.checksum()) {
                throw new AssertionError("List workload visit order diverged");
            }
            report(vanillaFirst ? "ArrayList" : "Gap list", first);
            report(vanillaFirst ? "Gap list" : "ArrayList", second);
        }
    }

    private static void report(String implementation, Trial trial) {
        long[] durations = trial.durations();
        Arrays.sort(durations);
        int p95 = (int) Math.ceil(durations.length * 0.95) - 1;
        double average = Arrays.stream(durations).average().orElseThrow();
        String allocation = trial.allocatedBytes() < 0
                ? "unavailable"
                : String.format(Locale.ROOT, "%,.0f B/iteration", (double) trial.allocatedBytes() / durations.length);
        System.out.printf(Locale.ROOT, "  %-9s mean %9.2f us  p95 %9.2f us  allocated %s  checksum %016x%n",
                implementation, average / 1_000, durations[p95] / 1_000.0, allocation, trial.checksum());
    }

    private static boolean[][] removalMasks(int size, int removals, int iterations) {
        Random random = new Random(SEED);
        boolean[][] masks = new boolean[iterations][size];
        for (boolean[] mask : masks) {
            int selected = 0;
            while (selected < removals) {
                int position = random.nextInt(size);
                if (!mask[position]) {
                    mask[position] = true;
                    selected++;
                }
            }
        }
        return masks;
    }

    private static Movement countMovement(boolean[][] masks, int warmup) {
        int size = masks[0].length;
        int gapAt = size;
        int liveEntries = size;
        long arrayMoves = 0;
        long gapMoves = 0;
        for (int tick = 0; tick < masks.length; tick++) {
            // The array starts with exactly one slot per ticker. Each pending merge fills the gap.
            long gapMovesThisTick = liveEntries - gapAt;
            long arrayMovesThisTick = 0;
            gapAt = size;
            liveEntries = size;
            for (int position = 0; position < size; position++) {
                if (masks[tick][position]) {
                    int logicalIndex = position - (size - liveEntries);
                    if (liveEntries < size) {
                        gapMovesThisTick += Math.abs(gapAt - logicalIndex);
                    }
                    arrayMovesThisTick += liveEntries - logicalIndex - 1;
                    liveEntries--;
                    gapAt = logicalIndex;
                }
            }
            if (tick >= warmup) {
                arrayMoves += arrayMovesThisTick;
                gapMoves += gapMovesThisTick;
            }
        }
        return new Movement(arrayMoves, gapMoves);
    }

    private static Trial time(boolean[][] masks, int removals, int warmup, Supplier<List<Token>> factory) {
        int size = masks[0].length;
        List<Token> active = factory.get();
        List<Token> initial = new ArrayList<>(size);
        for (int index = 0; index < size; index++) {
            initial.add(new Token(index));
        }
        active.addAll(initial);
        List<Token> pending = Collections.nCopies(removals, new Token(size));
        long[] durations = new long[masks.length - warmup];
        long checksum = 0;
        long allocationStart = 0;
        for (int tick = 0; tick < masks.length; tick++) {
            if (tick == warmup && ALLOCATIONS != null) {
                allocationStart = ALLOCATIONS.getCurrentThreadAllocatedBytes();
            }
            long start = System.nanoTime();
            if (tick != 0 && !pending.isEmpty()) {
                active.addAll(pending);
            }
            Iterator<Token> cursor = active.iterator();
            boolean[] remove = masks[tick];
            int index = 0;
            while (cursor.hasNext()) {
                Token token = cursor.next();
                checksum = checksum * 31 + token.id();
                if (remove[index]) {
                    cursor.remove();
                }
                index++;
            }
            long elapsed = System.nanoTime() - start;
            if (tick >= warmup) {
                durations[tick - warmup] = elapsed;
            }
            if (index != size || active.size() != size - removals) {
                throw new AssertionError("Unexpected workload size at iteration " + tick);
            }
        }
        long allocated = ALLOCATIONS == null ? -1 : ALLOCATIONS.getCurrentThreadAllocatedBytes() - allocationStart;
        return new Trial(durations, checksum, allocated);
    }

    private record Token(int id) {
    }

    private record Movement(long arrayList, long gapBuffer) {
    }

    private record Trial(long[] durations, long checksum, long allocatedBytes) {
    }
}
