package android.util;

import java.util.AbstractMap;
import java.util.AbstractSet;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Desktop stub: list-backed Map with Android's index-based accessors. */
public class ArrayMap<K, V> extends AbstractMap<K, V> {

    private final List<K> keys = new ArrayList<>();
    private final List<V> values = new ArrayList<>();

    public ArrayMap() {
    }

    public ArrayMap(int capacity) {
    }

    public ArrayMap(ArrayMap<K, V> map) {
        putAll(map);
    }

    public ArrayMap(Map<K, V> map) {
        putAll(map);
    }

    @Override
    public int size() {
        return keys.size();
    }

    @Override
    public boolean isEmpty() {
        return keys.isEmpty();
    }

    public int indexOfKey(Object key) {
        for (int i = 0; i < keys.size(); i++) {
            K k = keys.get(i);
            if (key == null ? k == null : key.equals(k)) return i;
        }
        return -1;
    }

    public int indexOfValue(Object value) {
        for (int i = 0; i < values.size(); i++) {
            V v = values.get(i);
            if (value == null ? v == null : value.equals(v)) return i;
        }
        return -1;
    }

    @Override
    public boolean containsKey(Object key) {
        return indexOfKey(key) >= 0;
    }

    @Override
    public boolean containsValue(Object value) {
        return indexOfValue(value) >= 0;
    }

    @Override
    public V get(Object key) {
        int index = indexOfKey(key);
        return index >= 0 ? values.get(index) : null;
    }

    public K keyAt(int index) {
        return keys.get(index);
    }

    public V valueAt(int index) {
        return values.get(index);
    }

    public V setValueAt(int index, V value) {
        return values.set(index, value);
    }

    @Override
    public V put(K key, V value) {
        int index = indexOfKey(key);
        if (index >= 0) return values.set(index, value);
        keys.add(key);
        values.add(value);
        return null;
    }

    @Override
    public void putAll(Map<? extends K, ? extends V> map) {
        for (Map.Entry<? extends K, ? extends V> e : map.entrySet()) put(e.getKey(), e.getValue());
    }

    public void putAll(ArrayMap<? extends K, ? extends V> map) {
        for (int i = 0; i < map.size(); i++) put(map.keyAt(i), map.valueAt(i));
    }

    @Override
    public V remove(Object key) {
        int index = indexOfKey(key);
        if (index < 0) return null;
        keys.remove(index);
        return values.remove(index);
    }

    public V removeAt(int index) {
        keys.remove(index);
        return values.remove(index);
    }

    @Override
    public void clear() {
        keys.clear();
        values.clear();
    }

    public void ensureCapacity(int minimumCapacity) {
    }

    @Override
    public Set<Map.Entry<K, V>> entrySet() {
        return new AbstractSet<Map.Entry<K, V>>() {
            @Override
            public Iterator<Map.Entry<K, V>> iterator() {
                return new Iterator<Map.Entry<K, V>>() {
                    private int index;

                    @Override
                    public boolean hasNext() {
                        return index < keys.size();
                    }

                    @Override
                    public Map.Entry<K, V> next() {
                        int i = index++;
                        return new SimpleEntry<>(keys.get(i), values.get(i));
                    }
                };
            }

            @Override
            public int size() {
                return keys.size();
            }
        };
    }

    @Override
    public Set<K> keySet() {
        return super.keySet();
    }

    @Override
    public Collection<V> values() {
        return super.values();
    }
}
