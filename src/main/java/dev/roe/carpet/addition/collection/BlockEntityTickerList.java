package dev.roe.carpet.addition.collection;

import java.util.AbstractList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Collection;
import java.util.Comparator;
import java.util.ConcurrentModificationException;
import java.util.Iterator;
import java.util.ListIterator;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.RandomAccess;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;

/** An ordered, server-thread list with one movable gap in its backing array. */
public final class BlockEntityTickerList<E> extends AbstractList<E> implements RandomAccess {
    private static final Object[] EMPTY = {};

    private final BooleanSupplier fastRemovalEnabled;
    private Object[] elements = EMPTY;
    // The gap is [gapStart, gapEnd). Every slot in it is null.
    private int gapStart;
    private int gapEnd;
    private int size;

    public BlockEntityTickerList() {
        this(() -> false);
    }

    public BlockEntityTickerList(BooleanSupplier fastRemovalEnabled) {
        this.fastRemovalEnabled = Objects.requireNonNull(fastRemovalEnabled);
    }

    public BlockEntityTickerList(BooleanSupplier fastRemovalEnabled, Collection<? extends E> initial) {
        this(fastRemovalEnabled);
        addAll(initial);
    }

    @Override
    public int size() {
        return size;
    }

    @Override
    public E get(int index) {
        return elementAt(Objects.checkIndex(index, size));
    }

    @Override
    @SuppressWarnings("unchecked")
    public E set(int index, E element) {
        int physical = physicalIndex(Objects.checkIndex(index, size));
        E previous = (E) elements[physical];
        elements[physical] = element;
        return previous;
    }

    @Override
    public boolean add(E element) {
        add(size, element);
        return true;
    }

    @Override
    public void add(int index, E element) {
        Objects.checkIndex(index, (long) size + 1);
        modCount++;
        makeGap(index, 1);
        elements[gapStart++] = element;
        size++;
    }

    @Override
    public boolean addAll(Collection<? extends E> source) {
        Object[] added = source.toArray();
        return insertAll(size, added);
    }

    @Override
    public boolean addAll(int index, Collection<? extends E> source) {
        Objects.checkIndex(index, (long) size + 1);
        return insertAll(index, source.toArray());
    }

    private boolean insertAll(int index, Object[] added) {
        modCount++;
        if (added.length == 0) {
            return false;
        }
        makeGap(index, added.length);
        System.arraycopy(added, 0, elements, gapStart, added.length);
        gapStart += added.length;
        size += added.length;
        return true;
    }

    @Override
    public E remove(int index) {
        E removed = elementAt(Objects.checkIndex(index, size));
        removeAt(index);
        return removed;
    }

    private void removeAt(int index) {
        boolean fast = fastRemovalEnabled.getAsBoolean();
        modCount++;
        if (fast) {
            moveGap(index);
            elements[gapEnd++] = null;
            size--;
        } else {
            // The rule can change with an interior gap. Restore a dense prefix
            // only when a removal uses the disabled path.
            moveGap(size);
            int moved = size - index - 1;
            if (moved > 0) {
                System.arraycopy(elements, index + 1, elements, index, moved);
            }
            elements[--size] = null;
            gapStart = size;
        }
    }

    @Override
    public void clear() {
        modCount++;
        Arrays.fill(elements, 0, gapStart, null);
        Arrays.fill(elements, gapEnd, elements.length, null);
        size = 0;
        gapStart = 0;
        gapEnd = elements.length;
    }

    @Override
    protected void removeRange(int fromIndex, int toIndex) {
        Objects.checkFromToIndex(fromIndex, toIndex, size);
        modCount++;
        int removed = toIndex - fromIndex;
        if (removed > 0) {
            moveGap(fromIndex);
            Arrays.fill(elements, gapEnd, gapEnd + removed, null);
            gapEnd += removed;
            size -= removed;
        }
    }

    @Override
    public boolean removeIf(Predicate<? super E> predicate) {
        Objects.requireNonNull(predicate);
        int end = size;
        int expected = modCount;
        BitSet removed = null;
        for (int index = 0; index < end; index++) {
            boolean selected = predicate.test(elementAt(index));
            checkForModification(expected);
            if (selected) {
                if (removed == null) {
                    removed = new BitSet(end);
                }
                removed.set(index);
            }
        }
        if (removed == null) {
            return false;
        }
        compact(removed);
        return true;
    }

    @Override
    public boolean removeAll(Collection<?> source) {
        return removeByMembership(source, true);
    }

    @Override
    public boolean retainAll(Collection<?> source) {
        return removeByMembership(source, false);
    }

    private boolean removeByMembership(Collection<?> source, boolean removeIfPresent) {
        Objects.requireNonNull(source);
        int end = size;
        int expected = modCount;
        int write = 0;
        while (write < end) {
            boolean present = source.contains(elementAt(write));
            checkForModification(expected);
            if (present == removeIfPresent) {
                break;
            }
            write++;
        }
        if (write == end) {
            return false;
        }

        // ArrayList exposes the compacted prefix to later contains callbacks,
        // and retains all unread entries when a contains callback throws.
        moveGap(end);
        int read = write + 1;
        try {
            while (read < end) {
                Object element = elements[read];
                boolean present = source.contains(element);
                checkForModification(expected);
                if (present != removeIfPresent) {
                    elements[write++] = element;
                }
                read++;
            }
        } finally {
            if (modCount == expected) {
                if (read < end) {
                    int unread = end - read;
                    System.arraycopy(elements, read, elements, write, unread);
                    write += unread;
                }
                discardSuffix(write, end - write);
            }
        }
        return true;
    }

    private void compact(BitSet removed) {
        moveGap(size);
        int write = removed.nextSetBit(0);
        for (int read = removed.nextClearBit(write + 1); read < size; read = removed.nextClearBit(read + 1)) {
            elements[write++] = elements[read];
        }
        discardSuffix(write, 1);
    }

    private void discardSuffix(int write, int modifications) {
        Arrays.fill(elements, write, size, null);
        size = write;
        gapStart = write;
        modCount += modifications;
    }

    @Override
    public void forEach(Consumer<? super E> action) {
        Objects.requireNonNull(action);
        int expected = modCount;
        int end = size;
        for (int index = 0; index < end && modCount == expected; index++) {
            action.accept(elementAt(index));
        }
        checkForModification(expected);
    }

    @Override
    public void replaceAll(UnaryOperator<E> operator) {
        Objects.requireNonNull(operator);
        int expected = modCount;
        for (int index = 0; index < size; index++) {
            E replacement = operator.apply(elementAt(index));
            checkForModification(expected);
            elements[physicalIndex(index)] = replacement;
        }
        modCount++;
    }

    @Override
    @SuppressWarnings("unchecked")
    public void sort(Comparator<? super E> comparator) {
        moveGap(size);
        int expected = modCount;
        Arrays.sort((E[]) elements, 0, size, comparator);
        checkForModification(expected);
        modCount++;
    }

    @Override
    public Object[] toArray() {
        Object[] snapshot = new Object[size];
        copyRange(0, size, snapshot, 0);
        return snapshot;
    }

    @Override
    @SuppressWarnings("unchecked")
    public <T> T[] toArray(T[] array) {
        T[] result = array.length >= size ? array : (T[]) Arrays.copyOf(EMPTY, size, array.getClass());
        copyRange(0, size, result, 0);
        if (result.length > size) {
            result[size] = null;
        }
        return result;
    }

    private void copyRange(int index, int length, Object[] destination, int offset) {
        int beforeGap = Math.clamp(gapStart - index, 0, length);
        if (beforeGap > 0) {
            System.arraycopy(elements, index, destination, offset, beforeGap);
        }
        if (beforeGap < length) {
            int afterGap = index + beforeGap + (gapEnd - gapStart);
            System.arraycopy(elements, afterGap, destination, offset + beforeGap, length - beforeGap);
        }
    }

    private int physicalIndex(int logical) {
        return logical < gapStart ? logical : logical + (gapEnd - gapStart);
    }

    @SuppressWarnings("unchecked")
    private E elementAt(int index) {
        return (E) elements[physicalIndex(index)];
    }

    private void makeGap(int index, int needed) {
        if (gapEnd - gapStart >= needed) {
            moveGap(index);
            return;
        }
        long required = (long) size + needed;
        if (required > Integer.MAX_VALUE) {
            throw new OutOfMemoryError("Ticker list is too large");
        }
        long grown = Math.max(10, (long) elements.length + elements.length / 2);
        int capacity = (int) Math.max(required, Math.min(grown, Integer.MAX_VALUE - 8));
        Object[] expanded = new Object[capacity];
        int suffixStart = capacity - (size - index);
        copyRange(0, index, expanded, 0);
        copyRange(index, size - index, expanded, suffixStart);
        elements = expanded;
        gapStart = index;
        gapEnd = suffixStart;
    }

    private void moveGap(int index) {
        if (index == gapStart) {
            return;
        }
        int width = gapEnd - gapStart;
        if (width != 0) {
            if (index < gapStart) {
                int moved = gapStart - index;
                System.arraycopy(elements, index, elements, gapEnd - moved, moved);
                Arrays.fill(elements, index, index + Math.min(width, moved), null);
            } else {
                int moved = index - gapStart;
                int newEnd = gapEnd + moved;
                System.arraycopy(elements, gapEnd, elements, gapStart, moved);
                Arrays.fill(elements, newEnd - Math.min(width, moved), newEnd, null);
            }
        }
        gapStart = index;
        gapEnd = index + width;
    }

    @Override
    public Iterator<E> iterator() {
        return new Cursor();
    }

    @Override
    public ListIterator<E> listIterator(int index) {
        Objects.checkIndex(index, (long) size + 1);
        return new BidirectionalCursor(index);
    }

    private void checkForModification(int expected) {
        if (modCount != expected) {
            throw new ConcurrentModificationException();
        }
    }

    private class Cursor implements Iterator<E> {
        int nextIndex;
        int lastReturned = -1;
        int expectedModCount = modCount;

        @Override
        public boolean hasNext() {
            return nextIndex != size;
        }

        @Override
        public E next() {
            checkForModification(expectedModCount);
            if (nextIndex >= size) {
                throw new NoSuchElementException();
            }
            lastReturned = nextIndex++;
            return elementAt(lastReturned);
        }

        @Override
        public void remove() {
            if (lastReturned < 0) {
                throw new IllegalStateException();
            }
            checkForModification(expectedModCount);
            removeAt(lastReturned);
            nextIndex = lastReturned;
            lastReturned = -1;
            expectedModCount = modCount;
        }

        @Override
        public void forEachRemaining(Consumer<? super E> action) {
            Objects.requireNonNull(action);
            int index = nextIndex;
            int end = size;
            if (index < end) {
                for (; index < end && modCount == expectedModCount; index++) {
                    action.accept(elementAt(index));
                }
                nextIndex = index;
                lastReturned = index - 1;
                checkForModification(expectedModCount);
            }
        }
    }

    private final class BidirectionalCursor extends Cursor implements ListIterator<E> {
        private BidirectionalCursor(int index) {
            nextIndex = index;
        }

        @Override
        public boolean hasPrevious() {
            return nextIndex != 0;
        }

        @Override
        public E previous() {
            checkForModification(expectedModCount);
            if (nextIndex == 0) {
                throw new NoSuchElementException();
            }
            lastReturned = --nextIndex;
            return elementAt(lastReturned);
        }

        @Override
        public int nextIndex() {
            return nextIndex;
        }

        @Override
        public int previousIndex() {
            return nextIndex - 1;
        }

        @Override
        public void set(E element) {
            if (lastReturned < 0) {
                throw new IllegalStateException();
            }
            checkForModification(expectedModCount);
            BlockEntityTickerList.this.set(lastReturned, element);
        }

        @Override
        public void add(E element) {
            checkForModification(expectedModCount);
            BlockEntityTickerList.this.add(nextIndex, element);
            nextIndex++;
            lastReturned = -1;
            expectedModCount = modCount;
        }
    }
}
