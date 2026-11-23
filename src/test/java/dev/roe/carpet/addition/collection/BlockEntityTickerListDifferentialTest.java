package dev.roe.carpet.addition.collection;

import java.util.AbstractCollection;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.ListIterator;
import java.util.Objects;
import java.util.Random;
import java.util.RandomAccess;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

public final class BlockEntityTickerListDifferentialTest {
    private static final int SEEDS = 32;
    private static final int STEPS = 1_000;

    private BlockEntityTickerListDifferentialTest() {
    }

    public static void main(String[] args) {
        for (boolean enabled : new boolean[]{false, true}) {
            List<String> vanillaTrace = tickScenario(rule -> new ArrayList<>(), enabled);
            same(vanillaTrace, tickScenario(BlockEntityTickerList::new, enabled), "scripted ticker snapshots and callbacks");
            matchingListOperations(enabled);
            for (int seed = 0; seed < SEEDS; seed++) {
                randomListOperations(enabled, seed);
            }
        }
        System.out.printf("ArrayList differential passed: scripted ticker trace, iterator and bulk edge cases, %,d randomized operations%n",
                2 * SEEDS * STEPS);
    }

    private static void matchingListOperations(boolean enabled) {
        AtomicBoolean rule = new AtomicBoolean(enabled);
        List<Integer> expected = new ArrayList<>();
        List<Integer> actual = new BlockEntityTickerList<>(rule::get);
        same(true, actual instanceof RandomAccess, "RandomAccess");
        matching(expected, actual, list -> {
            list.addAll(Arrays.asList(4, null, 7, -1, 7));
            ListIterator<Integer> cursor = list.listIterator(3);
            same(7, cursor.previous(), "previous");
            cursor.remove();
            same(Arrays.asList(4, null, -1, 7), new ArrayList<>(list), "immediate backward removal");
            cursor.add(8);
            same(8, cursor.previous(), "previous after insert");
            cursor.set(9);
            return cursor.next();
        }, "backward edit and duplicate position");
        matching(expected, actual, list -> {
            Iterator<Integer> cursor = list.iterator();
            List<Integer> visited = new ArrayList<>();
            String failure = exceptionName(() -> cursor.forEachRemaining(value -> {
                if (value != null && value == 9) {
                    throw new TestFailure();
                }
                visited.add(value);
            }));
            Collections.addAll(visited, cursor.next(), cursor.next());
            return Arrays.asList(failure, visited);
        }, "callback failure leaves iterator cursor unchanged");
        matching(expected, actual, list -> {
            Iterator<Integer> oldCursor = list.iterator();
            Iterator<Integer> remover = list.iterator();
            remover.next();
            remover.remove();
            return List.of(oldCursor.hasNext(), exceptionName(oldCursor::next), remover.hasNext());
        }, "another iterator sees structural removal");
        matching(expected, actual, list -> {
            ListIterator<Integer> cursor = list.listIterator(1);
            list.set(1, 10);
            return cursor.next();
        }, "set is visible to a live iterator");
        matching(expected, actual, list -> {
            Iterator<Integer> cursor = list.iterator();
            list.addAll(List.of());
            return exceptionName(cursor::next);
        }, "ArrayList empty addAll invalidation");
        matching(expected, actual, list -> {
            list.clear();
            Iterator<Integer> cursor = list.iterator();
            list.clear();
            return exceptionName(cursor::next);
        }, "ArrayList empty clear invalidation");
        matching(expected, actual, list -> {
            list.addAll(List.of(1, 2, 3, 4));
            Iterator<Integer> cursor = list.iterator();
            List<List<Integer>> observations = new ArrayList<>();
            String failure = exceptionName(() -> list.removeIf(value -> {
                observations.add(new ArrayList<>(list));
                if (value == 4) {
                    throw new TestFailure();
                }
                return value % 2 == 0;
            }));
            return List.of(failure, observations, cursor.next());
        }, "removeIf unchanged during callbacks and after failure");
        matching(expected, actual, list -> {
            List<List<Integer>> observations = new ArrayList<>();
            String failure = exceptionName(() -> list.removeAll(new AbstractCollection<Integer>() {
                @Override
                public Iterator<Integer> iterator() {
                    return Collections.emptyIterator();
                }

                @Override
                public int size() {
                    return 1;
                }

                @Override
                public boolean contains(Object value) {
                    observations.add(new ArrayList<>(list));
                    if (Objects.equals(value, 4)) {
                        throw new TestFailure();
                    }
                    return Objects.equals(value, 2);
                }
            }));
            return List.of(failure, observations);
        }, "removeAll callback observations and partial commit on failure");
        matching(expected, actual, list -> {
            List<Integer> view = list.subList(1, list.size());
            view.removeIf(value -> value % 2 != 0);
            view.add(8);
            view.replaceAll(value -> value * 2);
            return view.reversed().stream().toList();
        }, "bulk operations on live sublist and reversed view");
        matching(expected, actual, list -> {
            list.addAll(0, list);
            Collections.reverse(list);
            Random shuffle = new Random(521);
            Collections.shuffle(list, shuffle);
            var stream = list.stream();
            list.add(16);
            return List.of(stream.toList(), shuffle.nextLong());
        }, "TIS reorder commands and stream late binding");
        matching(expected, actual, list -> {
            ListIterator<Integer> cursor = list.listIterator();
            while (cursor.hasNext()) {
                cursor.next();
            }
            list.removeLast();
            List<Integer> visited = new ArrayList<>();
            return List.of(exceptionName(() -> cursor.forEachRemaining(visited::add)), visited);
        }, "forEachRemaining on an exhausted invalidated iterator");
        matching(expected, actual, list -> {
            list.clear();
            Integer shared = 7;
            list.addAll(List.of(shared, 2, shared, 4));
            Iterator<Integer> cursor = list.iterator();
            same(shared, cursor.next(), "first occurrence");
            same(2, cursor.next(), "entry between occurrences");
            same(shared, cursor.next(), "second occurrence");
            cursor.remove();
            same(List.of(7, 2, 4), list, "removing second occurrence preserves the first");
            Integer[] snapshot = list.toArray(new Integer[]{-1, -1, -1, -1, -1});
            return Arrays.asList(snapshot);
        }, "later duplicate removal and typed snapshot");
    }

    private static void randomListOperations(boolean initiallyEnabled, long seed) {
        AtomicBoolean rule = new AtomicBoolean(initiallyEnabled);
        Random random = new Random(seed);
        List<Integer> expected = new ArrayList<>();
        List<Integer> actual = new BlockEntityTickerList<>(rule::get);
        for (int step = 0; step < STEPS; step++) {
            int size = expected.size();
            int index = random.nextInt(size + 1);
            int end = random.nextInt(index, size + 1);
            int value = random.nextInt(-5, 6);
            int operation = size > 72 ? 8 : random.nextInt(23);
            long shuffleSeed = random.nextLong();
            String context = "initialMode=" + initiallyEnabled + ", seed=" + seed + ", step=" + step + ", operation=" + operation;
            if (operation == 22) {
                rule.set(!rule.get());
                sameContents(expected, actual, context);
                continue;
            }
            matching(expected, actual, list -> switch (operation) {
                case 0 -> list.add(value);
                case 1 -> mutate(() -> list.add(index, value));
                case 2 -> list.remove(index);
                case 3 -> list.set(index, value);
                case 4 -> list.remove(Integer.valueOf(value));
                case 5 -> list.addAll(index, Arrays.asList(value, null, value));
                case 6 -> list.addAll(List.of(value, -value));
                case 7 -> list.removeIf(number -> number == null || number > value);
                case 8 -> list.removeIf(number -> number == null || (number & 1) == (value & 1));
                case 9 -> list.removeAll(Arrays.asList(value, -value, null));
                case 10 -> list.retainAll(Arrays.asList(value, -value, null));
                case 11 -> mutate(() -> list.subList(index, end).clear());
                case 12 -> mutate(() -> list.replaceAll(number -> number == null ? value : -number));
                case 13 -> mutate(() -> list.sort(Comparator.nullsLast(Comparator.naturalOrder())));
                case 14 -> mutate(() -> Collections.reverse(list));
                case 15 -> mutate(() -> Collections.shuffle(list, new Random(shuffleSeed)));
                case 16 -> mutate(() -> list.listIterator(index).add(value));
                case 17 -> {
                    ListIterator<Integer> cursor = list.listIterator(index);
                    Integer previous = cursor.previous();
                    cursor.remove();
                    yield previous;
                }
                case 18 -> {
                    ListIterator<Integer> cursor = list.listIterator(index);
                    Integer next = cursor.next();
                    cursor.set(value);
                    yield next;
                }
                case 19 -> {
                    ListIterator<Integer> cursor = list.listIterator(index);
                    Iterator<Integer> remover = list.iterator();
                    if (remover.hasNext()) {
                        remover.next();
                        remover.remove();
                    }
                    yield List.of(cursor.hasNext(), cursor.nextIndex(), exceptionName(cursor::next));
                }
                case 20 -> list.subList(index, end).addAll(Collections.singletonList(value));
                case 21 -> list.addAll(list);
                default -> throw new AssertionError("Unknown operation " + operation);
            }, context);
        }
    }

    private static List<String> tickScenario(Function<BooleanSupplier, List<Ticker>> listFactory, boolean initiallyEnabled) {
        AtomicBoolean rule = new AtomicBoolean(initiallyEnabled);
        TickerWorld world = new TickerWorld(listFactory.apply(rule::get));
        Ticker repeated = new Ticker("duplicate", "old", false);
        repeated.removed = true;
        Ticker pending = new Ticker("pending", "registered-in-callback", false);
        Ticker reviver = new Ticker("reviver", "", false);
        reviver.callback = state -> {
            same(List.of("reviver", "duplicate", "unloaded", "expired", "thrower", "tail"),
                    state.ids(state.active), "same-tick observation after first occurrence was removed");
            state.observe("rebind");
            repeated.removed = false;
            repeated.binding = "new";
            state.register(pending);
            rule.set(!rule.get());
        };
        Ticker unloaded = new Ticker("unloaded", "", true);
        Ticker expired = new Ticker("expired", "", false);
        expired.removed = true;
        Ticker thrower = new Ticker("thrower", "", false);
        AtomicBoolean throwDuringTick = new AtomicBoolean(false);
        Ticker abortPending = new Ticker("abort-pending", "", false);
        thrower.callback = state -> {
            if (throwDuringTick.get()) {
                state.observe("before exception");
                state.register(abortPending);
                throw new TestFailure();
            }
        };
        Ticker tail = new Ticker("tail", "", false);
        List.of(repeated, reviver, repeated, unloaded, expired, thrower, tail).forEach(world::register);
        world.tick(true);
        world.observe("end tick 1");
        same(List.of("reviver", "duplicate", "unloaded", "thrower", "tail"), world.ids(world.active), "tick 1 active");
        same(List.of("pending"), world.ids(world.pending), "tick 1 pending");
        same(1L, world.trace.stream().filter("tick duplicate=new"::equals).count(), "reactivated occurrence ran once");
        same(false, world.trace.contains("tick pending=registered-in-callback"), "pending cannot run in registration tick");

        repeated.removed = true;
        int traceStart = world.trace.size();
        world.tick(false);
        world.observe("end frozen tick");
        same(List.of("reviver", "unloaded", "thrower", "tail", "pending"), world.ids(world.active), "frozen removal and pending merge");
        same(false, world.trace.subList(traceStart, world.trace.size()).stream().anyMatch(line -> line.startsWith("tick ") || line.startsWith("position ")),
                "freeze skips ticker callbacks and chunk checks");

        rule.set(initiallyEnabled);
        reviver.removed = true;
        throwDuringTick.set(true);
        same(TestFailure.class.getSimpleName(), exceptionName(() -> world.tick(true)), "interrupted tick");
        world.observe("end interrupted tick");
        same(List.of("unloaded", "thrower", "tail", "pending"), world.ids(world.active), "removal survives exception");
        same(true, world.ticking, "interruption preserves original ticking flag");
        Ticker afterAbort = new Ticker("after-abort", "", false);
        world.register(afterAbort);
        same(List.of("abort-pending", "after-abort"), world.ids(world.pending), "registrations still use pending after exception");

        rule.set(!rule.get());
        throwDuringTick.set(false);
        world.tick(true);
        world.observe("end recovery tick");
        same(List.of("unloaded", "thrower", "tail", "pending", "abort-pending", "after-abort"), world.ids(world.active), "recovery preserves append order");
        same(List.of(), world.pending, "recovery clears pending");
        return world.trace;
    }

    private static void matching(List<Integer> expected, List<Integer> actual,
                                 Function<List<Integer>, Object> operation, String description) {
        same(outcome(() -> operation.apply(expected)), outcome(() -> operation.apply(actual)), description);
        sameContents(expected, actual, description);
    }

    private static void sameContents(List<Integer> expected, List<Integer> actual, String description) {
        same(expected.size(), actual.size(), description + " size");
        same(Arrays.asList(expected.toArray()), Arrays.asList(actual.toArray()), description + " toArray");
        same(expected.stream().toList(), actual.stream().toList(), description + " stream");
        same(expected, actual, description + " equals");
        same(actual, expected, description + " symmetric equals");
        same(expected.hashCode(), actual.hashCode(), description + " hashCode");
    }

    private static void same(Object expected, Object actual, String description) {
        if (!Objects.equals(expected, actual)) {
            throw new AssertionError(description + " expected " + expected + " but got " + actual);
        }
    }

    private static Object mutate(Runnable operation) {
        operation.run();
        return null;
    }

    private static Outcome outcome(Supplier<?> action) {
        try {
            return new Outcome(action.get(), "");
        } catch (RuntimeException exception) {
            return new Outcome(null, exception.getClass().getSimpleName());
        }
    }

    private static String exceptionName(Runnable action) {
        return outcome(() -> mutate(action)).exception();
    }

    private record Outcome(Object value, String exception) {
    }

    private static final class TestFailure extends RuntimeException {
    }

    private static final class Ticker {
        private final String id;
        private final boolean unloaded;
        private String binding;
        private boolean removed;
        private Consumer<TickerWorld> callback = state -> {};

        private Ticker(String id, String binding, boolean unloaded) {
            this.id = id;
            this.binding = binding;
            this.unloaded = unloaded;
        }
    }

    private static final class TickerWorld {
        private final List<Ticker> active;
        private final List<Ticker> pending = new ArrayList<>();
        private final List<String> trace = new ArrayList<>();
        private boolean ticking;

        private TickerWorld(List<Ticker> active) {
            this.active = active;
        }

        private void register(Ticker ticker) {
            (ticking ? pending : active).add(ticker);
            trace.add("register " + ticker.id + " pending=" + ticking);
        }

        private List<String> ids(Collection<Ticker> tickers) {
            return tickers.stream().map(ticker -> ticker.id).toList();
        }

        private void observe(String point) {
            trace.add(point + " size=" + active.size() + " active=" + ids(active) + " pending=" + ids(pending));
        }

        private void tick(boolean runsNormally) {
            ticking = true;
            if (!pending.isEmpty()) {
                active.addAll(pending);
                pending.clear();
            }
            Iterator<Ticker> cursor = active.iterator();
            while (cursor.hasNext()) {
                Ticker ticker = cursor.next();
                trace.add("isRemoved " + ticker.id);
                if (ticker.removed) {
                    cursor.remove();
                } else if (runsNormally) {
                    trace.add("position " + ticker.id);
                    if (!ticker.unloaded) {
                        trace.add("tick " + ticker.id + "=" + ticker.binding);
                        ticker.callback.accept(this);
                    }
                }
            }
            ticking = false;
        }
    }
}
