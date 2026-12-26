package lightcone.recipe;

import java.util.AbstractCollection;
import java.util.AbstractMap;
import java.util.AbstractSet;
import java.util.Collection;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.Spliterator;
import java.util.Spliterators;
import java.util.function.Function;
import org.jspecify.annotations.Nullable;

/**
 * 依加入順序排列的 {@link Map}。走訪時看到的是開始那一刻的完整內容，別的執行緒同時修改也不會出錯。
 *
 * <p>連續修改時不複製，之後第一個走訪的人才複製一份。
 */
public final class SnapshotMap<K, V> extends AbstractMap<K, V> {

    /** 修改之後上鎖讀了這麼多次，就先把副本準備好，之後的讀取都不必上鎖。 */
    private static final int READS_BEFORE_COPY = 16;

    /** 修改與讀取都要先鎖住它。 */
    private final Map<K, V> latest;
    /** 目前的內容，發布之後不再改變；修改過還沒有人走訪時是 {@code null}。 */
    private volatile @Nullable Map<K, V> snapshot;
    /** 修改之後上鎖讀了幾次。 */
    private int reads;

    public SnapshotMap() {
        this(Map.of());
    }

    public SnapshotMap(final Map<? extends K, ? extends V> initial) {
        this.latest = new LinkedHashMap<>(initial);
    }

    private Map<K, V> snapshot() {
        final Map<K, V> current = this.snapshot;
        if (current != null) {
            return current;
        }
        synchronized (this.latest) {
            Map<K, V> copy = this.snapshot;
            if (copy == null) {
                this.snapshot = copy = new LinkedHashMap<>(this.latest);
            }
            return copy;
        }
    }

    /** 查一筆資料不必為它複製整份。 */
    private <R> R read(final Function<Map<K, V>, R> reader) {
        final Map<K, V> current = this.snapshot;
        if (current != null) {
            return reader.apply(current);
        }
        synchronized (this.latest) {
            if (++this.reads == READS_BEFORE_COPY) {
                this.snapshot();
            }
            return reader.apply(this.latest);
        }
    }

    private <R> R change(final Function<Map<K, V>, R> change) {
        synchronized (this.latest) {
            this.snapshot = null;
            this.reads = 0;
            return change.apply(this.latest);
        }
    }

    @Override
    public int size() {
        return this.read(Map::size);
    }

    @Override
    public boolean containsKey(final Object key) {
        return this.read(map -> map.containsKey(key));
    }

    @Override
    public @Nullable V get(final Object key) {
        final Map<K, V> current = this.snapshot;
        return current != null ? current.get(key) : this.read(map -> map.get(key));
    }

    @Override
    public @Nullable V put(final K key, final V value) {
        return this.change(map -> map.put(key, value));
    }

    @Override
    public @Nullable V remove(final Object key) {
        return this.change(map -> map.remove(key));
    }

    @Override
    public void clear() {
        this.change(map -> {
            map.clear();
            return null;
        });
    }

    @Override
    public Set<Map.Entry<K, V>> entrySet() {
        return new AbstractSet<>() {
            @Override
            public Iterator<Map.Entry<K, V>> iterator() {
                return SnapshotMap.this.iterator(Entry::new);
            }

            @Override
            public Spliterator<Map.Entry<K, V>> spliterator() {
                final Map<K, V> current = SnapshotMap.this.snapshot();
                return Spliterators.spliterator(SnapshotMap.this.iterator(current, Entry::new), current.size(), Spliterator.DISTINCT);
            }

            @Override
            public int size() {
                return SnapshotMap.this.size();
            }

            @Override
            public void clear() {
                SnapshotMap.this.clear();
            }
        };
    }

    @Override
    public Set<K> keySet() {
        return new AbstractSet<>() {
            @Override
            public Iterator<K> iterator() {
                return SnapshotMap.this.iterator(Map.Entry::getKey);
            }

            @Override
            public Spliterator<K> spliterator() {
                return SnapshotMap.this.snapshot().keySet().spliterator();
            }

            @Override
            public int size() {
                return SnapshotMap.this.size();
            }

            @Override
            public boolean contains(final Object key) {
                return SnapshotMap.this.containsKey(key);
            }

            @Override
            public boolean remove(final Object key) {
                return SnapshotMap.this.change(map -> map.keySet().remove(key));
            }

            @Override
            public void clear() {
                SnapshotMap.this.clear();
            }
        };
    }

    @Override
    public Collection<V> values() {
        return new AbstractCollection<>() {
            @Override
            public Iterator<V> iterator() {
                return SnapshotMap.this.iterator(Map.Entry::getValue);
            }

            @Override
            public Spliterator<V> spliterator() {
                return SnapshotMap.this.snapshot().values().spliterator();
            }

            @Override
            public int size() {
                return SnapshotMap.this.size();
            }

            @Override
            public void clear() {
                SnapshotMap.this.clear();
            }
        };
    }

    private <E> Iterator<E> iterator(final Function<Map.Entry<K, V>, E> element) {
        return this.iterator(this.snapshot(), element);
    }

    private <E> Iterator<E> iterator(final Map<K, V> current, final Function<Map.Entry<K, V>, E> element) {
        final Iterator<Map.Entry<K, V>> entries = current.entrySet().iterator();
        return new Iterator<>() {
            private Map.@Nullable Entry<K, V> last;

            @Override
            public boolean hasNext() {
                return entries.hasNext();
            }

            @Override
            public E next() {
                this.last = entries.next();
                return element.apply(this.last);
            }

            @Override
            public void remove() {
                if (this.last == null) {
                    throw new IllegalStateException();
                }
                SnapshotMap.this.remove(this.last.getKey());
                this.last = null;
            }
        };
    }

    /** 副本裡的內容不可以改，寫入時改到現在的內容。 */
    private final class Entry extends SimpleEntry<K, V> {

        private Entry(final Map.Entry<K, V> entry) {
            super(entry);
        }

        @Override
        public V setValue(final V value) {
            SnapshotMap.this.change(map -> map.replace(this.getKey(), Objects.requireNonNull(value)));
            return super.setValue(value);
        }
    }
}
