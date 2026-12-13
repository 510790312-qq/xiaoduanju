package com.github.catvod.net;

import android.text.TextUtils;
import android.util.ArrayMap;

import java.io.IOException;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.SocketAddress;
import java.net.URI;
import java.net.URLEncoder;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import okhttp3.Call;
import okhttp3.ConnectionPool;
import okhttp3.Dispatcher;
import okhttp3.Dns;
import okhttp3.FormBody;
import okhttp3.Headers;
import okhttp3.HttpUrl;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * HTTP helper jars call on the host; one shared client, the method set is
 * the union of the published CatVod variants. The shared client mirrors
 * the Android jar client ({@code TVBoxNet.base} plus follow-redirects):
 * connect 8s / read 20s / write 20s, pool 24 idle for 4 minutes,
 * dispatcher 48 requests / 8 per host, retry on connection failure,
 * LAN-direct proxy selection, system DNS/TLS, no cookie jar and no
 * User-Agent interceptor (the bare {@code okhttp/4.12.0} agent, exactly
 * as on Android).
 */
public class OkHttp {

    public static final String GET = "GET";
    public static final String POST = "POST";
    private static final long TIMEOUT = TimeUnit.SECONDS.toMillis(15);
    private static final MediaType JSON = MediaType.parse("application/json; charset=utf-8");

    private static class Holder {
        static final OkHttp INSTANCE = new OkHttp();
    }

    public interface ClientSource {
        OkHttpClient get();
    }

    private volatile ClientSource source;
    private volatile OkHttpClient client;

    private OkHttp() {
    }

    public static OkHttp get() {
        return Holder.INSTANCE;
    }

    /** Set once at start: shares the app's connection pool and dispatcher, built when the first jar needs it. */
    public static void setClient(ClientSource source) {
        get().source = source;
    }

    public static Dns dns() {
        return Dns.SYSTEM;
    }

    public static OkHttpClient client() {
        OkHttp self = get();
        if (self.client == null) {
            synchronized (OkHttp.class) {
                // Android: jar client = base.newBuilder().followRedirects(true)
                // .followSslRedirects(true). getBuilder() below is that base
                // (with redirects already on, so jars building from it get
                // the same client); a setClient source replaces the base.
                if (self.client == null) self.client = (self.source == null ? getBuilder() : self.source.get().newBuilder().followRedirects(true).followSslRedirects(true)).build();
            }
        }
        return self.client;
    }

    public static OkHttpClient client(long timeout) {
        return client().newBuilder().connectTimeout(timeout, TimeUnit.MILLISECONDS).readTimeout(timeout, TimeUnit.MILLISECONDS).writeTimeout(timeout, TimeUnit.MILLISECONDS).build();
    }

    public static OkHttpClient client(int timeout) {
        return client((long) timeout);
    }

    public static OkHttpClient client(boolean redirect, long timeout) {
        return client(timeout).newBuilder().followRedirects(redirect).followSslRedirects(redirect).build();
    }

    public static OkHttpClient noRedirect() {
        return client(false, TIMEOUT);
    }

    public static OkHttpClient player() {
        return client();
    }

    public static OkHttpClient.Builder getBuilder() {
        Dispatcher dispatcher = new Dispatcher();
        dispatcher.setMaxRequests(48);
        dispatcher.setMaxRequestsPerHost(8);
        return new OkHttpClient.Builder()
                .connectTimeout(8, TimeUnit.SECONDS)
                .readTimeout(20, TimeUnit.SECONDS)
                .writeTimeout(20, TimeUnit.SECONDS)
                .connectionPool(new ConnectionPool(24, 4, TimeUnit.MINUTES))
                .dispatcher(dispatcher)
                .retryOnConnectionFailure(true)
                .followRedirects(true)
                .followSslRedirects(true)
                .proxySelector(LAN_DIRECT_PROXY_SELECTOR);
    }

    /**
     * Android {@code TVBoxNet.LAN_DIRECT_PROXY_SELECTOR}: loopback and
     * private/LAN hosts go direct, everything else uses the system
     * default selector (on desktop that is where the Rust side's
     * {@code -Dhttp.proxyHost} etc. take effect).
     */
    private static final ProxySelector LAN_DIRECT_PROXY_SELECTOR = new ProxySelector() {
        @Override
        public List<Proxy> select(URI uri) {
            String host = uri == null || uri.getHost() == null ? "" : uri.getHost();
            if (isLoopbackHost(host) || isPrivateHost(host)) return Collections.singletonList(Proxy.NO_PROXY);
            try {
                ProxySelector system = ProxySelector.getDefault();
                if (system != null && system != this) {
                    List<Proxy> proxies = system.select(uri);
                    if (proxies != null && !proxies.isEmpty()) return proxies;
                }
            } catch (RuntimeException ignored) {
                // fall through to direct, as Android does
            }
            return Collections.singletonList(Proxy.NO_PROXY);
        }

        @Override
        public void connectFailed(URI uri, SocketAddress sa, IOException ioe) {
            try {
                ProxySelector system = ProxySelector.getDefault();
                if (system != null && system != this) system.connectFailed(uri, sa, ioe);
            } catch (RuntimeException ignored) {
            }
        }
    };

    private static String normalizeHost(String host) {
        String h = host == null ? "" : host.trim().toLowerCase(Locale.ROOT);
        if (h.startsWith("[")) h = h.substring(1);
        if (h.endsWith("]")) h = h.substring(0, h.length() - 1);
        return h;
    }

    private static boolean isLoopbackHost(String host) {
        String h = normalizeHost(host);
        return h.equals("localhost") || h.endsWith(".localhost") || h.equals("::1") || h.startsWith("127.");
    }

    private static boolean isPrivateHost(String host) {
        String h = normalizeHost(host);
        if (h.isEmpty()) return false;
        if (isLoopbackHost(h) || h.endsWith(".local") || h.endsWith(".lan")) return true;
        return isIpLiteral(h) && isBlockedIp(h);
    }

    private static boolean isIpLiteral(String host) {
        String h = host.replaceAll("^\\[|\\]$", "");
        if (h.matches("\\d{1,3}(\\.\\d{1,3}){3}")) return true;
        return h.contains(":") && h.matches("[0-9a-fA-F:.]+");
    }

    /** Android {@code NetGuard.isBlockedIP}: loopback/site/link-local, any-local, multicast, CGNAT, 0/8, IPv6 ULA. */
    private static boolean isBlockedIp(String ip) {
        InetAddress address;
        try {
            address = InetAddress.getByName(ip);
        } catch (Exception e) {
            return true;
        }
        if (address.isLoopbackAddress() || address.isSiteLocalAddress() || address.isLinkLocalAddress()
                || address.isAnyLocalAddress() || address.isMulticastAddress()) return true;
        byte[] bytes = address.getAddress();
        if (address instanceof Inet4Address) {
            int b0 = bytes[0] & 0xff;
            int b1 = bytes[1] & 0xff;
            if (b0 == 100 && b1 >= 64 && b1 <= 127) return true; // CGNAT
            if (b0 == 0) return true;
        }
        if (address instanceof Inet6Address && (bytes[0] & 0xfe) == 0xfc) return true; // ULA
        return false;
    }

    // ---------------------------------------------------------------------------------------------- text helpers

    public static String string(String url) {
        return string(client(), url);
    }

    public static String string(String url, long timeout) {
        return string(client(timeout), url);
    }

    public static String string(String url, Map<String, String> headers) {
        return string(client(), url, headers);
    }

    public static String string(String url, Map<String, String> params, Map<String, String> headers) {
        return string(client(), url, params, headers);
    }

    public static String string(OkHttpClient client, String url) {
        return string(client, url, null);
    }

    public static String string(OkHttpClient client, String url, Map<String, String> headers) {
        return string(client, url, null, headers);
    }

    public static String string(OkHttpClient client, String url, Map<String, String> params, Map<String, String> headers) {
        if (url == null || !url.startsWith("http")) return "";
        return execute(client, request(withQuery(url, params), headers)).getBody();
    }

    public static byte[] bytes(String url) {
        try (Response res = newCall(url).execute()) {
            ResponseBody body = res.body();
            return body == null ? new byte[0] : body.bytes();
        } catch (IOException e) {
            logFailure("bytes", hostOf(url), e);
            return new byte[0];
        } catch (IllegalArgumentException e) {
            return new byte[0];
        }
    }

    public static OkResult get(String url, Map<String, String> params, Map<String, String> headers) {
        return execute(client(), request(withQuery(url, params), headers));
    }

    public static String post(String url, Map<String, String> params) {
        return post(url, params, null).getBody();
    }

    public static OkResult post(String url, Map<String, String> params, Map<String, String> headers) {
        return post(client(), url, params, headers);
    }

    public static OkResult post(OkHttpClient client, String url, Map<String, String> params, Map<String, String> headers) {
        return execute(client, builder(url, headers).post(form(params)).build());
    }

    public static String post(String url, String json) {
        return post(url, json, null).getBody();
    }

    public static OkResult post(String url, String json, Map<String, String> headers) {
        return execute(client(), builder(url, headers).post(RequestBody.create(json, JSON)).build());
    }

    public static String getLocation(String url, Map<String, String> headers) {
        try (Response res = noRedirect().newCall(request(url, headers)).execute()) {
            return getLocation(res.headers().toMultimap());
        } catch (IOException | IllegalArgumentException e) {
            return null;
        }
    }

    public static String getLocation(Map<String, List<String>> headers) {
        for (Map.Entry<String, List<String>> e : headers.entrySet()) {
            if ("location".equalsIgnoreCase(e.getKey()) && !e.getValue().isEmpty()) return e.getValue().get(0);
        }
        return null;
    }

    // ---------------------------------------------------------------------------------------------- calls

    public static Call newCall(String url) {
        return newCall(client(), url);
    }

    public static Call newCall(String url, String tag) {
        return client().newCall(new Request.Builder().url(url).tag(tag).build());
    }

    public static Call newCall(String url, Headers headers) {
        return newCall(client(), url, headers);
    }

    public static Call newCall(String url, Map<String, String> headers) {
        return client().newCall(request(url, headers));
    }

    public static Call newCall(String url, Headers headers, ArrayMap<String, String> params) {
        return client().newCall(new Request.Builder().url(buildUrl(url, params)).headers(headers).build());
    }

    public static Call newCall(String url, Headers headers, RequestBody body) {
        return client().newCall(new Request.Builder().url(url).headers(headers).post(body).build());
    }

    public static Call newCall(String url, RequestBody body) {
        return newCall(client(), url, body);
    }

    public static Call newCall(OkHttpClient client, String url) {
        return client.newCall(new Request.Builder().url(url).build());
    }

    public static Call newCall(OkHttpClient client, String url, String tag) {
        return client.newCall(new Request.Builder().url(url).tag(tag).build());
    }

    public static Call newCall(OkHttpClient client, String url, Headers headers) {
        return client.newCall(new Request.Builder().url(url).headers(headers).build());
    }

    public static Call newCall(OkHttpClient client, String url, RequestBody body) {
        return client.newCall(new Request.Builder().url(url).post(body).build());
    }

    public static Call newCall(Request request) {
        return client().newCall(request);
    }

    public static void cancel(String tag) {
        cancel(client(), tag);
    }

    public static void cancel(Object tag) {
        cancel(client(), tag);
    }

    public static void cancel(OkHttpClient client, Object tag) {
        for (Call call : client.dispatcher().queuedCalls()) if (tag.equals(call.request().tag())) call.cancel();
        for (Call call : client.dispatcher().runningCalls()) if (tag.equals(call.request().tag())) call.cancel();
    }

    public static void cancelAll() {
        // the dispatcher is shared with the app: a jar may only cancel what it tagged
    }

    public static FormBody toBody(ArrayMap<String, String> params) {
        return form(params);
    }

    public static HttpUrl buildUrl(String url, ArrayMap<String, String> params) {
        HttpUrl.Builder builder = HttpUrl.get(url).newBuilder();
        if (params != null) for (Map.Entry<String, String> e : params.entrySet()) builder.addQueryParameter(e.getKey(), e.getValue());
        return builder.build();
    }

    // ---------------------------------------------------------------------------------------------- internals

    private static FormBody form(Map<String, String> params) {
        FormBody.Builder body = new FormBody.Builder();
        if (params != null) for (Map.Entry<String, String> e : params.entrySet()) body.add(e.getKey(), e.getValue() == null ? "" : e.getValue());
        return body.build();
    }

    private static String withQuery(String url, Map<String, String> params) {
        if (params == null || params.isEmpty()) return url;
        StringBuilder sb = new StringBuilder(url).append(url.contains("?") ? "&" : "?");
        for (Map.Entry<String, String> e : params.entrySet()) {
            try {
                sb.append(e.getKey()).append('=').append(URLEncoder.encode(e.getValue() == null ? "" : e.getValue(), "UTF-8")).append('&');
            } catch (IOException ignored) {
                // UTF-8 always exists
            }
        }
        return sb.substring(0, sb.length() - 1);
    }

    private static Request.Builder builder(String url, Map<String, String> headers) {
        Request.Builder builder = new Request.Builder().url(url);
        if (headers != null) for (Map.Entry<String, String> e : headers.entrySet()) if (!TextUtils.isEmpty(e.getKey()) && e.getValue() != null) builder.header(e.getKey(), e.getValue());
        return builder;
    }

    private static Request request(String url, Map<String, String> headers) {
        return builder(url, headers).build();
    }

    private static OkResult execute(OkHttpClient client, Request request) {
        try (Response res = client.newCall(request).execute()) {
            ResponseBody body = res.body();
            // Android parity: body.string() — content-type charset when
            // declared, UTF-8 otherwise. decode() below stays only for
            // SpiderApi.multiReq.
            return new OkResult(res.code(), body == null ? "" : body.string(), res.headers().toMultimap());
        } catch (IOException e) {
            logFailure("execute", request.url().host(), e);
            return new OkResult(500, "", new HashMap<>());
        } catch (IllegalArgumentException e) {
            return new OkResult(500, "", new HashMap<>());
        }
    }

    /** Failure diagnostics for stderr: host and exception only, never the full URL/query. Return semantics unchanged. */
    private static void logFailure(String op, String host, IOException e) {
        System.err.println("[jarhost] OkHttp." + op + " failed host=" + host
                + " " + e.getClass().getSimpleName()
                + (e.getMessage() == null ? "" : ": " + e.getMessage()));
    }

    private static String hostOf(String url) {
        try {
            HttpUrl parsed = url == null ? null : HttpUrl.parse(url);
            return parsed == null ? "?" : parsed.host();
        } catch (RuntimeException e) {
            return "?";
        }
    }

    /**
     * Body text with the declared charset when there is one, falling
     * back to GB18030 for bytes that are not valid UTF-8. Retained for
     * {@code SpiderApi.multiReq} only; {@link #execute} uses plain
     * {@code body.string()} like Android.
     */
    public static String decode(ResponseBody body) throws IOException {
        byte[] bytes = body.bytes();
        MediaType type = body.contentType();
        java.nio.charset.Charset charset = type == null ? null : type.charset();
        if (charset != null && !java.nio.charset.StandardCharsets.UTF_8.equals(charset)) {
            return new String(bytes, charset);
        }
        try {
            return java.nio.charset.StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                    .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                    .decode(java.nio.ByteBuffer.wrap(bytes)).toString()
                    .replaceFirst("^\uFEFF", "");
        } catch (java.nio.charset.CharacterCodingException notUtf8) {
            try {
                return new String(bytes, java.nio.charset.Charset.forName("GB18030"));
            } catch (RuntimeException noGb18030) {
                return new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
            }
        }
    }
}
