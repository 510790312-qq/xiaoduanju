package host;

import android.content.Context;
import android.content.res.AssetManager;
import android.os.Environment;

import com.github.catvod.Init;
import com.github.catvod.Proxy;
import com.github.catvod.crawler.Spider;
import com.github.catvod.crawler.SpiderApi;
import com.googlecode.d2j.dex.Dex2jar;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Desktop host for TVBox JAR spiders. One JSON object per line on stdin/stdout:
 *
 *   {"op":"init","jar":"...","converted":"...","sandbox":"...","proxyPort":12345,
 *    "siteKey":"...","api":"csp_Xxx","ext":"..."}        -> {"ok":true}
 *   {"op":"call","id":1,"method":"home","args":{...}}   -> {"id":1,"ok":true,"result":"..."}
 *   {"op":"shutdown"}                                   -> exits
 *
 * stdout carries protocol lines only: System.out is redirected to stderr so
 * spider/dex2jar prints cannot corrupt the stream. All logging is stderr.
 */
public final class Main {

    private final PrintStream protocolOut;
    private Spider spider;
    private ClassLoader loader;
    private Method staticProxy;

    private Main(PrintStream protocolOut) {
        this.protocolOut = protocolOut;
    }

    public static void main(String[] args) throws IOException {
        // Explicit UTF-8: the platform default charset (e.g. GBK on Windows) must not corrupt protocol lines.
        PrintStream protocolOut = new PrintStream(
                new java.io.FileOutputStream(java.io.FileDescriptor.out), true, "UTF-8");
        System.setOut(System.err);
        Main host = new Main(protocolOut);
        BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        String line;
        while ((line = in.readLine()) != null) {
            line = line.trim();
            if (line.isEmpty()) continue;
            JSONObject request;
            try {
                request = new JSONObject(line);
            } catch (RuntimeException e) {
                host.reply(new JSONObject().put("ok", false).put("error", "bad request JSON: " + e.getMessage()));
                continue;
            }
            String op = request.optString("op");
            if ("shutdown".equals(op)) {
                host.destroyQuietly();
                return;
            } else if ("init".equals(op)) {
                host.reply(host.init(request));
            } else if ("call".equals(op)) {
                host.reply(host.call(request));
            } else {
                JSONObject reply = new JSONObject().put("ok", false).put("error", "unknown op: " + op);
                if (request.has("id")) reply.put("id", request.opt("id"));
                host.reply(reply);
            }
        }
        host.destroyQuietly();
    }

    private synchronized void reply(JSONObject reply) {
        protocolOut.println(reply.toString());
        protocolOut.flush();
    }

    // ------------------------------------------------------------------ init

    private JSONObject init(JSONObject request) {
        try {
            destroyQuietly();
            spider = null;
            loader = null;
            staticProxy = null;

            File jar = new File(request.getString("jar"));
            if (!jar.isFile()) throw new IOException("jar 不存在: " + jar.getPath());
            String convertedPath = request.optString("converted", "");
            File sandbox = new File(request.getString("sandbox"));
            if (!sandbox.exists() && !sandbox.mkdirs()) throw new IOException("无法创建沙箱目录: " + sandbox.getPath());
            int proxyPort = request.optInt("proxyPort", 0);
            String siteKey = request.optString("siteKey", "");
            String api = request.optString("api", "");
            String ext = request.isNull("ext") ? "" : request.optString("ext", "");

            String className = "com.github.catvod.spider." + (api.startsWith("csp_") ? api.substring(4) : api);
            File loadFile = jar;
            if (hasDex(jar)) {
                if (convertedPath.isEmpty()) throw new IOException("dex jar 需要 converted 缓存路径");
                File converted = new File(convertedPath);
                boolean stale = !converted.isFile() || converted.lastModified() < jar.lastModified();
                // A converted cache from an interrupted/partial conversion can
                // be missing classes the dex actually has; reconvert instead
                // of reporting the spider class as absent from the jar.
                if (!stale && !jarMentionsClass(converted, className) && jarMentionsClass(jar, className)) {
                    System.err.println("[jarhost] converted cache missing " + className + ", reconverting");
                    stale = true;
                }
                if (stale) {
                    convert(jar, converted);
                }
                loadFile = converted;
            }

            // Converted jar first for classes; the original jar stays visible so
            // assets/resources bundled in it still resolve.
            List<URL> urls = new ArrayList<>();
            urls.add(loadFile.toURI().toURL());
            if (!loadFile.getCanonicalPath().equals(jar.getCanonicalPath())) urls.add(jar.toURI().toURL());
            loader = new ChildFirstClassLoader(urls.toArray(new URL[0]), Main.class.getClassLoader());
            Thread.currentThread().setContextClassLoader(loader);
            AssetManager.setResourceLoader(loader);

            Context context = new SandboxContext(sandbox);
            Environment.setSandboxRoot(sandbox);
            Init.set(context);
            if (proxyPort > 0) Proxy.set(proxyPort);

            // com.github.catvod.spider.Init.init(Context), when the jar has one.
            try {
                Class<?> initClass = loader.loadClass("com.github.catvod.spider.Init");
                Method initMethod = initClass.getMethod("init", Context.class);
                initMethod.invoke(null, context);
            } catch (ClassNotFoundException | NoSuchMethodException ignored) {
                // jar has no Init entry point
            } catch (InvocationTargetException e) {
                // Android logs and carries on; spider.init may still work.
                System.err.println("[jarhost] spider Init.init failed: " + describe(e.getCause()));
            }

            try {
                Class<?> proxyClass = loader.loadClass("com.github.catvod.spider.Proxy");
                staticProxy = proxyClass.getMethod("proxy", Map.class);
            } catch (Throwable ignored) {
                staticProxy = null;
            }

            Class<?> type;
            try {
                type = loader.loadClass(className);
            } catch (ClassNotFoundException e) {
                throw new ClassNotFoundException("JAR 里没有 " + api + " (" + className + ")"
                        + spiderClassSummary(loadFile, jar));
            }
            Constructor<?> constructor = type.getDeclaredConstructor();
            constructor.setAccessible(true);
            Object instance = constructor.newInstance();
            if (!(instance instanceof Spider)) {
                throw new IllegalStateException(api + " 不是 TVBox spider (" + className + ")");
            }
            spider = (Spider) instance;
            spider.siteKey = siteKey;
            System.err.println("[jarhost] init " + api + " ext=" + extShape(ext));
            // Newer jars (XBPQ/HBPQ family) dereference the host callback
            // without a null check, and some already use it inside
            // init(context, ext) to fetch the ext rule (api.multiReq).
            // Inject before init so that path works, and again after init
            // for jars whose initApi reads state init stored. Same instance
            // both times; a failing injection must not sink init itself.
            SpiderApi spiderApi = new SpiderApi();
            try {
                spider.initApi(spiderApi);
            } catch (Throwable e) {
                System.err.println("[jarhost] initApi before init failed: " + describe(e));
            }
            spider.init(context, ext);
            try {
                spider.initApi(spiderApi);
            } catch (Throwable e) {
                System.err.println("[jarhost] initApi after init failed: " + describe(e));
            }
            return new JSONObject().put("ok", true);
        } catch (Throwable e) {
            spider = null;
            return new JSONObject().put("ok", false).put("error", describe(unwrap(e)));
        }
    }

    /** True when the file is a zip carrying classes*.dex, or a raw dex. */
    private static boolean hasDex(File jar) throws IOException {
        byte[] magic = new byte[4];
        try (InputStream in = Files.newInputStream(jar.toPath())) {
            if (in.read(magic) == 4 && magic[0] == 'd' && magic[1] == 'e' && magic[2] == 'x' && magic[3] == '\n') {
                return true;
            }
        }
        try (ZipFile zip = new ZipFile(jar)) {
            java.util.Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                String name = entries.nextElement().getName();
                if (name.matches("classes[0-9]*\\.dex")) return true;
            }
        } catch (IOException notZip) {
            throw new IOException("jar 不是有效的 zip/dex 文件: " + jar.getPath(), notZip);
        }
        return false;
    }

    private static void convert(File jar, File converted) throws IOException {
        File parent = converted.getAbsoluteFile().getParentFile();
        if (parent != null && !parent.exists()) parent.mkdirs();
        System.err.println("[jarhost] dex2jar " + jar.getPath() + " -> " + converted.getPath());
        // Dex2jar.from(File) only reads classes.dex out of a zip, so multi-dex
        // jars are converted one dex at a time and merged (first dex wins).
        List<File> dexFiles = extractDexFiles(jar, parent);
        List<File> parts = new ArrayList<>();
        File tmp = new File(parent, converted.getName() + ".tmp-" + System.nanoTime());
        try {
            for (File dex : dexFiles) {
                File part = new File(parent, converted.getName() + ".part-" + System.nanoTime() + ".jar");
                Dex2jar.from(dex).skipDebug(true).to(part.toPath());
                parts.add(part);
            }
            mergeJars(parts, tmp);
            Files.move(tmp.toPath(), converted.toPath(), StandardCopyOption.REPLACE_EXISTING);
            // dex2jar output has no StackMapTable; recompute frames or the JVM verifier rejects it.
            StackMapFixer.fix(converted, jar);
        } finally {
            if (tmp.exists()) tmp.delete();
            for (File part : parts) part.delete();
            for (File dex : dexFiles) if (!dex.equals(jar)) dex.delete();
        }
    }


    /** True when the jar mentions the class: a `.class` entry, or the dex
     *  type descriptor inside a classes*.dex entry (stored uncompressed). */
    private static boolean jarMentionsClass(File file, String className) {
        String entryName = className.replace('.', '/') + ".class";
        byte[] descriptor = ("L" + className.replace('.', '/') + ";")
                .getBytes(StandardCharsets.UTF_8);
        try (ZipFile zip = new ZipFile(file)) {
            java.util.Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                if (entry.getName().equals(entryName)) return true;
                if (entry.getName().matches("classes[0-9]*\\.dex")) {
                    try (InputStream in = zip.getInputStream(entry)) {
                        if (containsBytes(readAll(in), descriptor)) return true;
                    }
                }
            }
            return false;
        } catch (IOException notZip) {
            // Raw dex file.
            try {
                return containsBytes(Files.readAllBytes(file.toPath()), descriptor);
            } catch (IOException e) {
                return false;
            }
        }
    }

    private static boolean containsBytes(byte[] haystack, byte[] needle) {
        outer:
        for (int i = 0; i + needle.length <= haystack.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (haystack[i + j] != needle[j]) continue outer;
            }
            return true;
        }
        return false;
    }

    /** "，该 JAR 内 spider 类共 N 个（如 A、B）" for missing-class errors. */
    private static String spiderClassSummary(File loadFile, File jar) {
        java.util.TreeSet<String> names = new java.util.TreeSet<>();
        for (File file : new File[]{loadFile, jar}) {
            try (ZipFile zip = new ZipFile(file)) {
                java.util.Enumeration<? extends ZipEntry> entries = zip.entries();
                while (entries.hasMoreElements()) {
                    String name = entries.nextElement().getName();
                    if (name.startsWith("com/github/catvod/spider/") && name.endsWith(".class")
                            && !name.contains("$")) {
                        names.add(name.substring("com/github/catvod/spider/".length(),
                                name.length() - ".class".length()));
                    }
                }
            } catch (IOException ignored) {
                // raw dex: class list not enumerable here
            }
        }
        if (names.isEmpty()) return "，该 JAR 内没有可识别的 spider 类";
        StringBuilder sb = new StringBuilder("，该 JAR 内 spider 类共 ")
                .append(names.size()).append(" 个（如 ");
        int shown = 0;
        for (String name : names) {
            if (shown == 6) break;
            if (shown > 0) sb.append("、");
            sb.append(name);
            shown++;
        }
        return sb.append("）").toString();
    }

    /** Dex payloads of the jar as temp files, in classes.dex, classes2.dex, ... order. */
    private static List<File> extractDexFiles(File jar, File dir) throws IOException {
        List<File> result = new ArrayList<>();
        try (ZipFile zip = new ZipFile(jar)) {
            List<ZipEntry> dexEntries = new ArrayList<>();
            java.util.Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                if (entry.getName().matches("classes[0-9]*\\.dex")) dexEntries.add(entry);
            }
            dexEntries.sort((a, b) -> Integer.compare(dexIndex(a.getName()), dexIndex(b.getName())));
            for (ZipEntry entry : dexEntries) {
                File dex = new File(dir, entry.getName() + ".tmp-" + System.nanoTime());
                try (InputStream in = zip.getInputStream(entry)) {
                    Files.copy(in, dex.toPath());
                }
                result.add(dex);
            }
        } catch (IOException notZip) {
            // raw .dex file: convert it as-is
            result.add(jar);
        }
        if (result.isEmpty()) throw new IOException("jar 里没有 classes*.dex: " + jar.getPath());
        return result;
    }

    private static int dexIndex(String name) {
        String digits = name.substring("classes".length(), name.length() - ".dex".length());
        return digits.isEmpty() ? 1 : Integer.parseInt(digits);
    }

    private static void mergeJars(List<File> parts, File target) throws IOException {
        java.util.Set<String> seen = new java.util.HashSet<>();
        byte[] buffer = new byte[16384];
        try (java.util.zip.ZipOutputStream out = new java.util.zip.ZipOutputStream(Files.newOutputStream(target.toPath()))) {
            for (File part : parts) {
                try (java.util.zip.ZipInputStream in = new java.util.zip.ZipInputStream(Files.newInputStream(part.toPath()))) {
                    ZipEntry entry;
                    while ((entry = in.getNextEntry()) != null) {
                        if (!seen.add(entry.getName())) continue;
                        out.putNextEntry(new ZipEntry(entry.getName()));
                        int n;
                        while ((n = in.read(buffer)) != -1) out.write(buffer, 0, n);
                        out.closeEntry();
                    }
                }
            }
        }
    }

    // ------------------------------------------------------------------ call

    private JSONObject call(JSONObject request) {
        Object id = request.opt("id");
        try {
            if (spider == null) throw new IllegalStateException("尚未 init 或 init 失败");
            Thread.currentThread().setContextClassLoader(loader);
            String method = request.optString("method");
            JSONObject args = request.optJSONObject("args");
            if (args == null) args = new JSONObject();
            JSONObject reply = new JSONObject().put("id", id).put("ok", true);
            if ("proxy".equals(method)) {
                reply.put("result", proxy(args));
            } else {
                String result = dispatch(method, args);
                if (("home".equals(method) || "homeVideo".equals(method))
                        && (result == null || result.trim().isEmpty()
                            || result.replace(" ", "").contains("\"class\":[]"))) {
                    // The empty-class failure mode is otherwise invisible
                    // in logs: the spider swallows its own rule-fetch /
                    // parse failure and answers normally.
                    System.err.println("[jarhost] " + method + " returned "
                            + (result == null ? "null" : "length " + result.length())
                            + ": " + summarize(result));
                }
                reply.put("result", result == null ? "" : result);
            }
            return reply;
        } catch (Throwable e) {
            return new JSONObject().put("id", id).put("ok", false).put("error", describe(unwrap(e)));
        }
    }

    private String dispatch(String method, JSONObject args) throws Exception {
        switch (method) {
            case "home":
                return spider.homeContent(args.optBoolean("filter", false));
            case "homeVideo":
                return spider.homeVideoContent();
            case "category": {
                HashMap<String, String> extend = new HashMap<>();
                JSONObject extendJson = args.optJSONObject("extend");
                if (extendJson != null) {
                    Iterator<String> keys = extendJson.keys();
                    while (keys.hasNext()) {
                        String key = keys.next();
                        extend.put(key, extendJson.isNull(key) ? "" : extendJson.optString(key, ""));
                    }
                }
                return spider.categoryContent(args.optString("tid", ""), args.optString("pg", "1"),
                        args.optBoolean("filter", false), extend);
            }
            case "detail":
                return spider.detailContent(stringList(args.optJSONArray("ids")));
            case "search": {
                // Same fallback as Android: page 1 tries the 2-arg form first.
                String key = args.optString("key", "");
                boolean quick = args.optBoolean("quick", false);
                String pg = args.optString("pg", "1");
                if (!pg.isEmpty() && !"1".equals(pg)) return spider.searchContent(key, quick, pg);
                String result = spider.searchContent(key, quick);
                if (result == null || result.isEmpty()) result = spider.searchContent(key, quick, "1");
                return result;
            }
            case "player":
                return spider.playerContent(args.optString("flag", ""), args.optString("id", ""),
                        stringList(args.optJSONArray("vipFlags")));
            case "action":
                return spider.action(args.optString("action", ""));
            default:
                throw new IllegalArgumentException("unknown method: " + method);
        }
    }

    private JSONObject proxy(JSONObject args) throws Exception {
        HashMap<String, String> params = new HashMap<>();
        JSONObject paramsJson = args.optJSONObject("params");
        if (paramsJson != null) {
            Iterator<String> keys = paramsJson.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                params.put(key, paramsJson.isNull(key) ? "" : paramsJson.optString(key, ""));
            }
        }
        Object raw = null;
        if (staticProxy != null) {
            try {
                raw = staticProxy.invoke(null, params);
            } catch (InvocationTargetException e) {
                throw e.getCause() instanceof Exception ? (Exception) e.getCause() : e;
            }
        }
        if (raw == null) raw = spider.proxyLocal(params);
        if (raw == null) {
            return new JSONObject().put("code", 404).put("type", "text/plain")
                    .put("b64", "").put("headers", new JSONObject());
        }
        if (!(raw instanceof Object[])) {
            throw new IllegalStateException("proxy 返回了非 Object[]: " + raw.getClass().getName());
        }
        Object[] reply = (Object[]) raw;
        if (reply.length < 3) throw new IllegalStateException("proxy 返回数组长度不足 3: " + reply.length);
        int code = reply[0] instanceof Number ? ((Number) reply[0]).intValue()
                : Integer.parseInt(String.valueOf(reply[0]));
        String type = reply[1] == null ? "application/octet-stream" : String.valueOf(reply[1]);
        byte[] body;
        Object payload = reply[2];
        if (payload == null) body = new byte[0];
        else if (payload instanceof byte[]) body = (byte[]) payload;
        else if (payload instanceof InputStream) body = readAll((InputStream) payload);
        else body = String.valueOf(payload).getBytes(StandardCharsets.UTF_8);
        JSONObject headers = new JSONObject();
        if (reply.length > 3 && reply[3] instanceof Map) {
            for (Map.Entry<?, ?> entry : ((Map<?, ?>) reply[3]).entrySet()) {
                if (entry.getKey() != null && entry.getValue() != null) {
                    headers.put(String.valueOf(entry.getKey()), String.valueOf(entry.getValue()));
                }
            }
        }
        return new JSONObject().put("code", code).put("type", type)
                .put("b64", Base64.getEncoder().encodeToString(body)).put("headers", headers);
    }

    private static byte[] readAll(InputStream in) throws IOException {
        try (InputStream input = in) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[16384];
            for (int n; (n = input.read(buffer)) != -1; ) {
                out.write(buffer, 0, n);
                if (out.size() > 64 * 1024 * 1024) throw new IOException("proxy 响应超过 64MB");
            }
            return out.toByteArray();
        }
    }

    private static List<String> stringList(JSONArray array) {
        List<String> list = new ArrayList<>();
        if (array != null) {
            for (int i = 0; i < array.length(); i++) {
                list.add(array.isNull(i) ? "" : array.optString(i, ""));
            }
        }
        return list;
    }

    private void destroyQuietly() {
        if (spider != null) {
            try {
                spider.destroy();
            } catch (Throwable ignored) {
            }
        }
    }

    /** ext shape + length for logs; the address itself never logs. */
    private static String extShape(String ext) {
        String t = ext == null ? "" : ext.trim();
        if (t.isEmpty()) return "empty";
        String lower = t.toLowerCase(java.util.Locale.ROOT);
        String shape;
        if (t.startsWith("{") || t.startsWith("[")) shape = "inline-rule";
        else if (lower.startsWith("http://") || lower.startsWith("https://")) shape = "remote-rule";
        else if (lower.startsWith("clan://")) shape = "clan";
        else if (lower.startsWith("file://")) shape = "file";
        else if (t.startsWith("./") || t.startsWith("../") || t.startsWith("/")) shape = "relative-path";
        else shape = "text";
        return shape + "(len=" + t.length() + ")";
    }


    /** One-line, URL-redacted summary of a spider return for logs. */
    private static String summarize(String result) {
        if (result == null) return "null";
        String collapsed = result.replaceAll("\\s+", " ").trim();
        collapsed = collapsed.replaceAll("https?://[^\\s\"'<>\\)\\]}]+", "https://...");
        return collapsed.length() > 200 ? collapsed.substring(0, 200) : collapsed;
    }

    // ------------------------------------------------------------------ errors

    private static Throwable unwrap(Throwable e) {
        while (e instanceof InvocationTargetException && e.getCause() != null) e = e.getCause();
        return e;
    }

    /** "类名: 信息", with the missing class/library spelled out for linkage errors. */
    static String describe(Throwable e) {
        if (e == null) return "unknown error";
        String message = e.getMessage();
        StringBuilder sb = new StringBuilder(e.getClass().getName());
        if (e instanceof NoClassDefFoundError) {
            sb.append(": 缺失类 ").append(String.valueOf(message).replace('/', '.'));
            sb.append("（jar 依赖的类在桌面宿主不存在）");
        } else if (e instanceof UnsatisfiedLinkError) {
            sb.append(": 原生库加载失败 ").append(message);
            sb.append("（桌面宿主不支持 jar 内置 .so）");
        } else if (e instanceof ClassNotFoundException) {
            sb.append(": 缺失类 ").append(message);
        } else if (message != null && !message.isEmpty()) {
            sb.append(": ").append(message);
        }
        Throwable cause = e.getCause();
        if (cause != null && cause != e && !(e instanceof NoClassDefFoundError)) {
            sb.append(" <- ").append(cause.getClass().getName());
            if (cause.getMessage() != null) sb.append(": ").append(cause.getMessage());
        }
        return sb.toString();
    }
}
