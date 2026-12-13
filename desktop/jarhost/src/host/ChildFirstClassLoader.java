package host;

import java.net.URL;
import java.net.URLClassLoader;

/**
 * Loads a spider jar the way the Android JarLoader does: packages jars bundle
 * themselves (net/utils/bean/parser/spider helpers) come from the jar first,
 * because that copy matches the code it was compiled with; everything else
 * (android.* stubs, catvod crawler/Init/Proxy, okhttp/gson/jsoup/org.json)
 * comes from the host classpath.
 */
final class ChildFirstClassLoader extends URLClassLoader {

    private static final String[] OWN = {
            "com.github.catvod.net.",
            "com.github.catvod.utils.",
            "com.github.catvod.bean.",
            "com.github.catvod.spider.",
            "com.github.catvod.parser.",
    };

    ChildFirstClassLoader(URL[] urls, ClassLoader parent) {
        super(urls, parent);
    }

    @Override
    protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
        for (String prefix : OWN) {
            if (name.startsWith(prefix)) {
                synchronized (getClassLoadingLock(name)) {
                    Class<?> loaded = findLoadedClass(name);
                    if (loaded != null) {
                        if (resolve) resolveClass(loaded);
                        return loaded;
                    }
                    try {
                        Class<?> found = findClass(name);
                        if (resolve) resolveClass(found);
                        return found;
                    } catch (ClassNotFoundException notBundled) {
                        // fall through to the host copy
                    }
                }
                break;
            }
        }
        return super.loadClass(name, resolve);
    }
}
