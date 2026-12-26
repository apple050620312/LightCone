package lightcone.recipe;

import com.google.common.collect.ForwardingSet;
import com.google.common.collect.ForwardingSetMultimap;
import com.google.common.collect.Multimap;
import com.google.common.collect.Multimaps;
import com.google.common.collect.SetMultimap;
import java.util.AbstractSet;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.Spliterator;
import org.jspecify.annotations.Nullable;

/**
 * 依種類分組的 {@link SnapshotMap}：讀取不必上鎖，走訪時看到的是開始那一刻的完整內容。
 *
 * <p>順序和 {@link com.google.common.collect.LinkedHashMultimap} 相同：{@link #entries} 依加入的先後，不會把同一種排在一起。
 */
public final class SnapshotMultimap<K, V> extends ForwardingSetMultimap<K, V> {

    private final Map<K, Collection<V>> groups = new SnapshotMap<>();
    private final SetMultimap<K, V> content = Multimaps.newSetMultimap(this.groups, () -> Collections.newSetFromMap(new SnapshotMap<>()));
    /** 加入的先後。直接從 {@link #values} 之類的檢視移除時不會更新，所以只用來排序。 */
    private final Map<Map.Entry<K, V>, Boolean> order = new SnapshotMap<>();

    public SnapshotMultimap(final Multimap<? extends K, ? extends V> initial) {
        this.putAll(initial);
    }

    @Override
    protected SetMultimap<K, V> delegate() {
        return this.content;
    }

    @Override
    public synchronized boolean put(final K key, final V value) {
        final Map.Entry<K, V> entry = Map.entry(key, value); // 不接受 null，要在修改之前就發現
        if (!this.content.put(key, value)) {
            return false;
        }
        this.order.remove(entry);
        this.order.put(entry, Boolean.TRUE);
        return true;
    }

    @Override
    public boolean putAll(final K key, final Iterable<? extends V> values) {
        boolean changed = false;
        for (final V value : values) {
            changed |= this.put(key, value);
        }
        return changed;
    }

    @Override
    public boolean putAll(final Multimap<? extends K, ? extends V> multimap) {
        boolean changed = false;
        for (final Map.Entry<? extends K, ? extends V> entry : multimap.entries()) {
            changed |= this.put(entry.getKey(), entry.getValue());
        }
        return changed;
    }

    @Override
    public synchronized boolean remove(final @Nullable Object key, final @Nullable Object value) {
        if (!this.content.remove(key, value)) {
            return false;
        }
        this.order.remove(Map.entry(key, value));
        return true;
    }

    @Override
    public synchronized Set<V> removeAll(final @Nullable Object key) {
        final Set<V> removed = this.content.removeAll(key);
        removed.forEach(value -> this.order.remove(Map.entry(key, value)));
        return removed;
    }

    @Override
    public synchronized Set<V> replaceValues(final K key, final Iterable<? extends V> values) {
        final Set<V> removed = this.removeAll(key);
        this.putAll(key, values);
        return removed;
    }

    @Override
    public synchronized void clear() {
        this.content.clear();
        this.order.clear();
    }

    @Override
    public Set<V> get(final K key) {
        final Set<V> group = this.content.get(key);
        return new ForwardingSet<>() {
            @Override
            protected Set<V> delegate() {
                return group;
            }

            @Override
            public boolean add(final V value) {
                return SnapshotMultimap.this.put(key, value);
            }

            @Override
            public boolean addAll(final Collection<? extends V> values) {
                return SnapshotMultimap.this.putAll(key, values);
            }

            @Override
            public boolean remove(final @Nullable Object value) {
                return SnapshotMultimap.this.remove(key, value);
            }

            @Override
            public boolean removeAll(final Collection<?> values) {
                return this.standardRemoveAll(values);
            }

            @Override
            public boolean retainAll(final Collection<?> values) {
                return this.standardRetainAll(values);
            }

            @Override
            public void clear() {
                SnapshotMultimap.this.removeAll(key);
            }

            // Guava 的檢視在走訪途中遇到這一種全部移除又加入時，會丟出 ConcurrentModificationException
            @Override
            public Iterator<V> iterator() {
                final Collection<V> values = SnapshotMultimap.this.groups.get(key);
                return values == null ? Collections.emptyIterator() : new Removing<>(values.iterator()) {
                    @Override
                    void remove(final V value) {
                        SnapshotMultimap.this.remove(key, value);
                    }
                };
            }

            @Override
            public Spliterator<V> spliterator() {
                return group.spliterator();
            }
        };
    }

    @Override
    public Set<Map.Entry<K, V>> entries() {
        return new AbstractSet<>() {
            @Override
            public Iterator<Map.Entry<K, V>> iterator() {
                return new Removing<>(SnapshotMultimap.this.ordered().iterator()) {
                    @Override
                    void remove(final Map.Entry<K, V> entry) {
                        SnapshotMultimap.this.remove(entry.getKey(), entry.getValue());
                    }
                };
            }

            @Override
            public Spliterator<Map.Entry<K, V>> spliterator() {
                return SnapshotMultimap.this.ordered().spliterator();
            }

            @Override
            public int size() {
                return SnapshotMultimap.this.size();
            }

            @Override
            public boolean contains(final Object entry) {
                return SnapshotMultimap.this.content.entries().contains(entry);
            }

            @Override
            public boolean remove(final Object entry) {
                return entry instanceof final Map.Entry<?, ?> removed && SnapshotMultimap.this.remove(removed.getKey(), removed.getValue());
            }

            @Override
            public void clear() {
                SnapshotMultimap.this.clear();
            }
        };
    }

    private synchronized List<Map.Entry<K, V>> ordered() {
        final List<Map.Entry<K, V>> entries = new ArrayList<>(this.order.keySet());
        if (entries.size() != this.content.size()) {
            entries.removeIf(entry -> !this.content.containsEntry(entry.getKey(), entry.getValue()));
        }
        return entries;
    }

    private abstract static class Removing<E> implements Iterator<E> {

        private final Iterator<E> elements;
        private @Nullable E last;

        private Removing(final Iterator<E> elements) {
            this.elements = elements;
        }

        abstract void remove(E element);

        @Override
        public boolean hasNext() {
            return this.elements.hasNext();
        }

        @Override
        public E next() {
            return this.last = this.elements.next();
        }

        @Override
        public void remove() {
            if (this.last == null) {
                throw new IllegalStateException();
            }
            this.remove(this.last);
            this.last = null;
        }
    }
}
