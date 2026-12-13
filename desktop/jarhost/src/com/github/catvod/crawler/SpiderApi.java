package com.github.catvod.crawler;

import com.github.catvod.Proxy;
import com.github.catvod.net.OkHttp;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import okhttp3.FormBody;
import okhttp3.Headers;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * Host callback type some jars reference. The host never injects an
 * instance (Android has no such class and injects nothing; see
 * {@link Spider#initApi(SpiderApi)}): this class exists so jars
 * referencing the type do not die with NoClassDefFoundError, and a
 * spider that news it itself gets working methods.
 *
 * <p>Method signatures follow the published CatVod host ABI; every
 * method is failure-tolerant because spiders call them without
 * try/catch.
 */
public class SpiderApi {

    public SpiderApi() {
    }

    /** Root address of the app's loopback proxy service, trailing slash included. */
    public String getAddress(boolean local) {
        try {
            return "http://127.0.0.1:" + Proxy.getPort() + "/";
        } catch (Throwable th) {
            return "";
        }
    }

    public String getPort() {
        try {
            return String.valueOf(Proxy.getPort());
        } catch (Throwable th) {
            return "";
        }
    }

    public void log(String msg) {
        try {
            SpiderDebug.log(msg);
        } catch (Throwable ignored) {
        }
    }

    /** ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE: a desktop window is landscape. */
    public int getScreenOrientation() {
        return 0;
    }

    /**
     * Concurrent batch request. Elements look like
     * {@code {"url":"...","method":"GET|POST","headers":{...},"data":...,"postType":"form|json"}};
     * the result is a JSON array in input order, each element the parsed JSON
     * body when it parses, otherwise the raw text ("" on failure).
     */
    public String multiReq(JsonArray array) {
        if (array == null || array.size() == 0) return "";
        ExecutorService executor = Executors.newFixedThreadPool(Math.min(array.size(), 6));
        try {
            List<Future<String>> futures = new ArrayList<>();
            for (JsonElement element : array) {
                // Keep one result slot per input element: spiders index
                // the result array by request position, so dropping a
                // malformed element would shift every later result.
                if (!element.isJsonObject()) {
                    futures.add(java.util.concurrent.CompletableFuture.completedFuture(""));
                    continue;
                }
                final JsonObject request = element.getAsJsonObject();
                futures.add(executor.submit(() -> request(request)));
            }
            JsonArray result = new JsonArray();
            for (Future<String> future : futures) result.add(toResult(future.get()));
            return result.toString();
        } catch (Throwable th) {
            SpiderDebug.log(th);
            return "";
        } finally {
            executor.shutdownNow();
        }
    }

    /** Wraps a page URL for the host's web sniffing parser, in the wire format spiders expect. */
    public String webParse(String url, String flag) {
        try {
            if (url == null || url.isEmpty()) return "";
            String encoded = Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(url.getBytes(StandardCharsets.UTF_8));
            return "proxy://go=SuperParse&flag=" + (flag == null ? "" : flag) + "&url=" + encoded;
        } catch (Throwable th) {
            return "";
        }
    }

    private static String request(JsonObject request) {
        try {
            String url = string(request, "url");
            if (url.isEmpty()) return "";
            Request.Builder builder = new Request.Builder().url(url).headers(headers(request.get("headers")));
            if ("POST".equalsIgnoreCase(string(request, "method"))) builder.post(body(request));
            try (Response response = OkHttp.client().newCall(builder.build()).execute()) {
                ResponseBody responseBody = response.body();
                return responseBody == null ? "" : OkHttp.decode(responseBody);
            }
        } catch (Throwable th) {
            SpiderDebug.log(th);
            return "";
        }
    }

    private static JsonElement toResult(String text) {
        if (text == null) return new JsonPrimitive("");
        String trimmed = text.trim();
        if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
            try {
                return JsonParser.parseString(trimmed);
            } catch (Throwable ignored) {
                // fall through to the raw text
            }
        }
        return new JsonPrimitive(text);
    }

    private static RequestBody body(JsonObject request) {
        JsonElement data = request.get("data");
        if (data == null || data.isJsonNull()) return RequestBody.create(null, "");
        if ("form".equalsIgnoreCase(string(request, "postType")) && data.isJsonObject()) {
            FormBody.Builder builder = new FormBody.Builder();
            for (Map.Entry<String, JsonElement> entry : data.getAsJsonObject().entrySet()) {
                builder.add(entry.getKey(), entry.getValue().getAsString());
            }
            return builder.build();
        }
        return RequestBody.create(null, data.isJsonPrimitive() ? data.getAsString() : data.toString());
    }

    private static Headers headers(JsonElement element) {
        if (element == null || !element.isJsonObject()) return new Headers.Builder().build();
        try {
            Map<String, String> map = new HashMap<>();
            for (Map.Entry<String, JsonElement> entry : element.getAsJsonObject().entrySet()) {
                map.put(entry.getKey(), entry.getValue().getAsString());
            }
            return Headers.of(map);
        } catch (Throwable th) {
            return new Headers.Builder().build();
        }
    }

    private static String string(JsonObject object, String key) {
        JsonElement element = object.get(key);
        return element == null || element.isJsonNull() ? "" : element.getAsString();
    }
}
