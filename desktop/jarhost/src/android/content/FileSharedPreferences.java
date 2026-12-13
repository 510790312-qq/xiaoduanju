package android.content;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * SharedPreferences persisted as a .properties file inside the sandbox.
 * Values carry a one-letter type tag (s/i/l/f/b/t=set) so types survive a restart.
 */
final class FileSharedPreferences implements SharedPreferences {

    private final File file;
    private final Map<String, Object> values = new HashMap<>();
    private final List<OnSharedPreferenceChangeListener> listeners = new CopyOnWriteArrayList<>();

    FileSharedPreferences(File file) {
        this.file = file;
        load();
    }

    private void load() {
        if (!file.isFile()) return;
        Properties props = new Properties();
        try (Reader reader = new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8)) {
            props.load(reader);
        } catch (IOException e) {
            System.err.println("[jarhost] cannot read prefs " + file + ": " + e);
            return;
        }
        for (String key : props.stringPropertyNames()) {
            String raw = props.getProperty(key);
            if (raw == null || raw.length() < 2 || raw.charAt(1) != ':') continue;
            String body = raw.substring(2);
            try {
                switch (raw.charAt(0)) {
                    case 's': values.put(key, body); break;
                    case 'i': values.put(key, Integer.valueOf(body)); break;
                    case 'l': values.put(key, Long.valueOf(body)); break;
                    case 'f': values.put(key, Float.valueOf(body)); break;
                    case 'b': values.put(key, Boolean.valueOf(body)); break;
                    case 't': {
                        Set<String> set = new HashSet<>();
                        if (!body.isEmpty()) {
                            for (String part : body.split(",")) {
                                set.add(new String(Base64.getUrlDecoder().decode(part), StandardCharsets.UTF_8));
                            }
                        }
                        values.put(key, set);
                        break;
                    }
                    default: break;
                }
            } catch (RuntimeException ignored) {
                // a corrupt entry is dropped, like Android dropping a corrupt prefs file entry
            }
        }
    }

    private synchronized boolean persist() {
        Properties props = new Properties();
        for (Map.Entry<String, Object> e : values.entrySet()) {
            Object v = e.getValue();
            if (v == null) continue;
            if (v instanceof String) props.setProperty(e.getKey(), "s:" + v);
            else if (v instanceof Integer) props.setProperty(e.getKey(), "i:" + v);
            else if (v instanceof Long) props.setProperty(e.getKey(), "l:" + v);
            else if (v instanceof Float) props.setProperty(e.getKey(), "f:" + v);
            else if (v instanceof Boolean) props.setProperty(e.getKey(), "b:" + v);
            else if (v instanceof Set) {
                StringBuilder sb = new StringBuilder();
                for (Object item : (Set<?>) v) {
                    if (sb.length() > 0) sb.append(',');
                    sb.append(Base64.getUrlEncoder().withoutPadding()
                            .encodeToString(String.valueOf(item).getBytes(StandardCharsets.UTF_8)));
                }
                props.setProperty(e.getKey(), "t:" + sb);
            } else props.setProperty(e.getKey(), "s:" + v);
        }
        File parent = file.getParentFile();
        if (parent != null && !parent.exists()) parent.mkdirs();
        File tmp = new File(parent, file.getName() + ".tmp");
        try (Writer writer = new OutputStreamWriter(new FileOutputStream(tmp), StandardCharsets.UTF_8)) {
            props.store(writer, null);
        } catch (IOException e) {
            System.err.println("[jarhost] cannot write prefs " + file + ": " + e);
            return false;
        }
        if (!tmp.renameTo(file)) {
            // Windows cannot rename over an existing file
            if (file.exists() && !file.delete()) return false;
            return tmp.renameTo(file);
        }
        return true;
    }

    private void notifyChanged(String key) {
        for (OnSharedPreferenceChangeListener listener : listeners) {
            try {
                listener.onSharedPreferenceChanged(this, key);
            } catch (RuntimeException ignored) {
            }
        }
    }

    @Override
    public synchronized Map<String, ?> getAll() {
        return new HashMap<>(values);
    }

    @Override
    public synchronized String getString(String key, String defValue) {
        Object v = values.get(key);
        if (v == null) return defValue;
        return (String) v;
    }

    @Override
    @SuppressWarnings("unchecked")
    public synchronized Set<String> getStringSet(String key, Set<String> defValues) {
        Object v = values.get(key);
        if (v == null) return defValues;
        return new HashSet<>((Set<String>) v);
    }

    @Override
    public synchronized int getInt(String key, int defValue) {
        Object v = values.get(key);
        if (v == null) return defValue;
        return (Integer) v;
    }

    @Override
    public synchronized long getLong(String key, long defValue) {
        Object v = values.get(key);
        if (v == null) return defValue;
        return (Long) v;
    }

    @Override
    public synchronized float getFloat(String key, float defValue) {
        Object v = values.get(key);
        if (v == null) return defValue;
        return (Float) v;
    }

    @Override
    public synchronized boolean getBoolean(String key, boolean defValue) {
        Object v = values.get(key);
        if (v == null) return defValue;
        return (Boolean) v;
    }

    @Override
    public synchronized boolean contains(String key) {
        return values.containsKey(key);
    }

    @Override
    public Editor edit() {
        return new EditorImpl();
    }

    @Override
    public void registerOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener listener) {
        if (listener != null) listeners.add(listener);
    }

    @Override
    public void unregisterOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener listener) {
        listeners.remove(listener);
    }

    boolean deleteFile() {
        synchronized (this) {
            values.clear();
        }
        return !file.exists() || file.delete();
    }

    private final class EditorImpl implements Editor {
        private final Map<String, Object> pending = new HashMap<>();
        private boolean clearAll;

        @Override public Editor putString(String key, String value) { pending.put(key, value); return this; }
        @Override public Editor putStringSet(String key, Set<String> v) { pending.put(key, v == null ? null : new HashSet<>(v)); return this; }
        @Override public Editor putInt(String key, int value) { pending.put(key, value); return this; }
        @Override public Editor putLong(String key, long value) { pending.put(key, value); return this; }
        @Override public Editor putFloat(String key, float value) { pending.put(key, value); return this; }
        @Override public Editor putBoolean(String key, boolean value) { pending.put(key, value); return this; }
        @Override public Editor remove(String key) { pending.put(key, null); return this; }
        @Override public Editor clear() { clearAll = true; return this; }

        @Override
        public boolean commit() {
            List<String> changed = new ArrayList<>();
            synchronized (FileSharedPreferences.this) {
                if (clearAll) {
                    changed.addAll(values.keySet());
                    values.clear();
                }
                for (Map.Entry<String, Object> e : pending.entrySet()) {
                    if (e.getValue() == null) values.remove(e.getKey());
                    else values.put(e.getKey(), e.getValue());
                    changed.add(e.getKey());
                }
            }
            boolean ok = persist();
            for (String key : changed) notifyChanged(key);
            return ok;
        }

        @Override
        public void apply() {
            commit();
        }
    }
}
