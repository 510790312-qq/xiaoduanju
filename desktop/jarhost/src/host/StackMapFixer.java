package host;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.util.HashMap;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/**
 * dex2jar emits classes without StackMapTable frames, which the JVM verifier
 * rejects ("Expecting a stackmap frame"). Recompute frames with ASM while
 * copying the converted jar; common-super-class lookups resolve against the
 * converted jar plus the host classpath, falling back to Object.
 */
final class StackMapFixer {

    private StackMapFixer() {
    }

    static void fix(File convertedJar, File originalJar) throws IOException {
        URL[] urls = {convertedJar.toURI().toURL(), originalJar.toURI().toURL()};
        final URLClassLoader resolver = new URLClassLoader(urls, StackMapFixer.class.getClassLoader());
        final Map<String, String> superCache = new HashMap<>();
        File tmp = new File(convertedJar.getParentFile(), convertedJar.getName() + ".frames-" + System.nanoTime());
        try {
            try (ZipInputStream in = new ZipInputStream(Files.newInputStream(convertedJar.toPath()));
                 ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(tmp.toPath()))) {
                ZipEntry entry;
                byte[] buffer = new byte[16384];
                while ((entry = in.getNextEntry()) != null) {
                    out.putNextEntry(new ZipEntry(entry.getName()));
                    if (entry.getName().endsWith(".class")) {
                        byte[] bytes = readAll(in, buffer);
                        out.write(recompute(bytes, resolver, superCache));
                    } else {
                        int n;
                        while ((n = in.read(buffer)) != -1) out.write(buffer, 0, n);
                    }
                    out.closeEntry();
                }
            }
            Files.move(tmp.toPath(), convertedJar.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } finally {
            if (tmp.exists()) tmp.delete();
            resolver.close();
        }
    }

    private static byte[] recompute(byte[] bytes, final ClassLoader resolver, final Map<String, String> superCache) {
        try {
            ClassReader reader = new ClassReader(bytes);
            // Note: do not pass the reader to the writer; that enables ASM's
            // verbatim method copy, which skips frame computation entirely.
            ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_FRAMES | ClassWriter.COMPUTE_MAXS) {
                @Override
                protected String getCommonSuperClass(String type1, String type2) {
                    String key = type1 + ' ' + type2;
                    String cached = superCache.get(key);
                    if (cached != null) return cached;
                    String result = commonSuperClass(type1, type2, resolver);
                    superCache.put(key, result);
                    return result;
                }
            };
            reader.accept(writer, ClassReader.EXPAND_FRAMES);
            return writer.toByteArray();
        } catch (Throwable e) {
            // Leave the class as dex2jar made it; loading will report the real problem.
            System.err.println("[jarhost] stackmap recompute failed, keeping original class: " + e);
            return bytes;
        }
    }

    private static String commonSuperClass(String type1, String type2, ClassLoader resolver) {
        try {
            Class<?> class1 = load(type1, resolver);
            Class<?> class2 = load(type2, resolver);
            if (class1.isAssignableFrom(class2)) return type1;
            if (class2.isAssignableFrom(class1)) return type2;
            if (class1.isInterface() || class2.isInterface()) return "java/lang/Object";
            do {
                class1 = class1.getSuperclass();
            } while (class1 != null && !class1.isAssignableFrom(class2));
            return class1 == null ? "java/lang/Object" : class1.getName().replace('.', '/');
        } catch (Throwable e) {
            return "java/lang/Object";
        }
    }

    private static Class<?> load(String internalName, ClassLoader resolver) throws ClassNotFoundException {
        return Class.forName(internalName.replace('/', '.'), false, resolver);
    }

    private static byte[] readAll(InputStream in, byte[] buffer) throws IOException {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        int n;
        while ((n = in.read(buffer)) != -1) out.write(buffer, 0, n);
        return out.toByteArray();
    }
}
