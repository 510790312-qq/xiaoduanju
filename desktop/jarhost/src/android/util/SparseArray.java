package android.util;

import java.util.TreeMap;

/** Desktop stub backed by a TreeMap. */
public class SparseArray<E> implements Cloneable {

    private final TreeMap<Integer, E> map = new TreeMap<>();

    public SparseArray() {
    }

    public SparseArray(int initialCapacity) {
    }

    public E get(int key) {
        return map.get(key);
    }

    public E get(int key, E valueIfKeyNotFound) {
        E value = map.get(key);
        return value == null && !map.containsKey(key) ? valueIfKeyNotFound : value;
    }

    public void put(int key, E value) {
        map.put(key, value);
    }

    public void append(int key, E value) {
        map.put(key, value);
    }

    public void delete(int key) {
        map.remove(key);
    }

    public void remove(int key) {
        map.remove(key);
    }

    public void removeAt(int index) {
        map.remove(keyAt(index));
    }

    public void clear() {
        map.clear();
    }

    public int size() {
        return map.size();
    }

    public int keyAt(int index) {
        int i = 0;
        for (Integer key : map.keySet()) {
            if (i++ == index) return key;
        }
        throw new IndexOutOfBoundsException(String.valueOf(index));
    }

    public E valueAt(int index) {
        return map.get(keyAt(index));
    }

    public int indexOfKey(int key) {
        int i = 0;
        for (Integer k : map.keySet()) {
            if (k == key) return i;
            i++;
        }
        return -1;
    }

    public int indexOfValue(E value) {
        int i = 0;
        for (E v : map.values()) {
            if (value == null ? v == null : value.equals(v)) return i;
            i++;
        }
        return -1;
    }

    @Override
    @SuppressWarnings("unchecked")
    public SparseArray<E> clone() {
        SparseArray<E> copy = new SparseArray<>();
        copy.map.putAll(map);
        return copy;
    }

    @Override
    public String toString() {
        return map.toString();
    }
}
