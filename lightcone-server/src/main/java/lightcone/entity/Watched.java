package lightcone.entity;

import java.util.AbstractMap;
import java.util.AbstractSet;
import java.util.Collection;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * 內容改變時會通知的集合，順序和內容與包在裡面的集合相同。
 *
 * <p>有些外掛用反射取得生物的行為、感測器或記憶清單，然後直接增減。這些清單另外有攤平的版本，改變時要重做，
 * 否則外掛的修改不會生效。迭代器、檢視與 {@code removeIf} 這類方法都經過同樣的地方，所以也會通知。
 */
public final class Watched {

    private Watched() {}

    public static <K, V> Map<K, V> map(final Map<K, V> map, final Runnable changed) {
        return new WatchedMap<>(map, changed);
    }

    public static <E> Set<E> set(final Runnable changed) {
        return new WatchedSet<>(changed);
    }

    /** 這個集合改變時會不會通知；外掛可能放進自己建立的集合。 */
    public static boolean isWatched(final Object collection) {
        return collection instanceof WatchedMap || collection instanceof WatchedSet;
    }

    private static final class WatchedMap<K, V> extends AbstractMap<K, V> {

        private final Map<K, V> map;
        private final Runnable changed;

        private WatchedMap(final Map<K, V> map, final Runnable changed) {
            this.map = map;
            this.changed = changed;
        }

        @Override
        public int size() {
            return this.map.size();
        }

        @Override
        public boolean containsKey(final Object key) {
            return this.map.containsKey(key);
        }

        @Override
        public V get(final Object key) {
            return this.map.get(key);
        }

        @Override
        public V put(final K key, final V value) {
            final V previous = this.map.put(key, value);
            this.changed.run();
            return previous;
        }

        @Override
        public V remove(final Object key) {
            final V previous = this.map.remove(key);
            this.changed.run();
            return previous;
        }

        @Override
        public void clear() {
            this.map.clear();
            this.changed.run();
        }

        @Override
        public Set<Entry<K, V>> entrySet() {
            return new AbstractSet<>() {
                @Override
                public int size() {
                    return WatchedMap.this.map.size();
                }

                @Override
                public void clear() {
                    WatchedMap.this.clear();
                }

                @Override
                public Iterator<Entry<K, V>> iterator() {
                    final Iterator<Entry<K, V>> entries = WatchedMap.this.map.entrySet().iterator();
                    return new Iterator<>() {
                        @Override
                        public boolean hasNext() {
                            return entries.hasNext();
                        }

                        @Override
                        public Entry<K, V> next() {
                            return new WatchedEntry<>(entries.next(), WatchedMap.this.changed);
                        }

                        @Override
                        public void remove() {
                            entries.remove();
                            WatchedMap.this.changed.run();
                        }
                    };
                }
            };
        }
    }

    private static final class WatchedEntry<K, V> implements Map.Entry<K, V> {

        private final Map.Entry<K, V> entry;
        private final Runnable changed;

        private WatchedEntry(final Map.Entry<K, V> entry, final Runnable changed) {
            this.entry = entry;
            this.changed = changed;
        }

        @Override
        public K getKey() {
            return this.entry.getKey();
        }

        @Override
        public V getValue() {
            return this.entry.getValue();
        }

        @Override
        public V setValue(final V value) {
            final V previous = this.entry.setValue(value);
            this.changed.run();
            return previous;
        }

        @Override
        public boolean equals(final Object other) {
            return this.entry.equals(other);
        }

        @Override
        public int hashCode() {
            return this.entry.hashCode();
        }

        @Override
        public String toString() {
            return this.entry.toString();
        }
    }

    /** 每個生物有好幾十個，所以直接繼承，不另外包一層。 */
    private static final class WatchedSet<E> extends LinkedHashSet<E> {

        private final transient Runnable changed;

        private WatchedSet(final Runnable changed) {
            this.changed = changed;
        }

        @Override
        public boolean add(final E element) {
            final boolean added = super.add(element);
            this.changed.run();
            return added;
        }

        @Override
        public boolean remove(final Object element) {
            final boolean removed = super.remove(element);
            this.changed.run();
            return removed;
        }

        @Override
        public boolean removeAll(final Collection<?> elements) {
            final boolean removed = super.removeAll(elements);
            this.changed.run();
            return removed;
        }

        @Override
        public void clear() {
            super.clear();
            this.changed.run();
        }

        @Override
        public Iterator<E> iterator() {
            final Iterator<E> elements = super.iterator();
            return new Iterator<>() {
                @Override
                public boolean hasNext() {
                    return elements.hasNext();
                }

                @Override
                public E next() {
                    return elements.next();
                }

                @Override
                public void remove() {
                    elements.remove();
                    WatchedSet.this.changed.run();
                }
            };
        }

        // 這幾個從最後面增減，父類別不經過上面的方法。
        @Override
        public void addFirst(final E element) {
            super.addFirst(element);
            this.changed.run();
        }

        @Override
        public void addLast(final E element) {
            super.addLast(element);
            this.changed.run();
        }

        @Override
        public E removeFirst() {
            final E removed = super.removeFirst();
            this.changed.run();
            return removed;
        }

        @Override
        public E removeLast() {
            final E removed = super.removeLast();
            this.changed.run();
            return removed;
        }
    }
}
