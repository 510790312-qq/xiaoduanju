package android.content.res;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;

/**
 * Desktop stub: assets are read from the spider jar itself
 * (entries under {@code assets/} first, then the bare path).
 */
public class AssetManager {

    public static final int ACCESS_UNKNOWN = 0;
    public static final int ACCESS_RANDOM = 1;
    public static final int ACCESS_STREAMING = 2;
    public static final int ACCESS_BUFFER = 3;

    private static volatile ClassLoader resourceLoader;

    /** Host hook: the class loader that can see the user jar's resources. */
    public static void setResourceLoader(ClassLoader loader) {
        resourceLoader = loader;
    }

    public InputStream open(String fileName) throws IOException {
        String name = fileName.startsWith("/") ? fileName.substring(1) : fileName;
        ClassLoader[] loaders = {resourceLoader, Thread.currentThread().getContextClassLoader(),
                AssetManager.class.getClassLoader()};
        for (ClassLoader loader : loaders) {
            if (loader == null) continue;
            InputStream in = loader.getResourceAsStream("assets/" + name);
            if (in != null) return in;
            in = loader.getResourceAsStream(name);
            if (in != null) return in;
        }
        throw new FileNotFoundException(fileName);
    }

    public InputStream open(String fileName, int accessMode) throws IOException {
        return open(fileName);
    }

    public String[] list(String path) throws IOException {
        return new String[0];
    }

    public void close() {
    }
}
