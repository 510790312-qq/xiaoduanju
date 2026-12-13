package android.webkit;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Desktop stub: in-memory cookie jar keyed by host, process-wide singleton. */
public class CookieManager {

    private static final CookieManager INSTANCE = new CookieManager();

    private final Map<String, Map<String, String>> cookies = new ConcurrentHashMap<>();
    private volatile boolean acceptCookie = true;

    private CookieManager() {
    }

    public static CookieManager getInstance() {
        return INSTANCE;
    }

    private static String hostOf(String url) {
        if (url == null) return "";
        String host = url;
        int scheme = host.indexOf("://");
        if (scheme >= 0) host = host.substring(scheme + 3);
        int slash = host.indexOf('/');
        if (slash >= 0) host = host.substring(0, slash);
        int colon = host.lastIndexOf(':');
        if (colon > 0) host = host.substring(0, colon);
        return host.toLowerCase();
    }

    public void setAcceptCookie(boolean accept) {
        acceptCookie = accept;
    }

    public boolean acceptCookie() {
        return acceptCookie;
    }

    public void setCookie(String url, String value) {
        if (!acceptCookie || value == null) return;
        String host = hostOf(url);
        Map<String, String> jar = cookies.get(host);
        if (jar == null) {
            jar = new LinkedHashMap<>();
            Map<String, String> raced = cookies.putIfAbsent(host, jar);
            if (raced != null) jar = raced;
        }
        synchronized (jar) {
            for (String part : value.split(";")) {
                String pair = part.trim();
                int eq = pair.indexOf('=');
                if (eq <= 0) continue;
                String name = pair.substring(0, eq).trim();
                // attributes of a Set-Cookie header, not cookies themselves
                if (name.equalsIgnoreCase("path") || name.equalsIgnoreCase("domain")
                        || name.equalsIgnoreCase("expires") || name.equalsIgnoreCase("max-age")
                        || name.equalsIgnoreCase("secure") || name.equalsIgnoreCase("httponly")
                        || name.equalsIgnoreCase("samesite")) continue;
                jar.put(name, pair.substring(eq + 1).trim());
            }
        }
    }

    public void setCookie(String url, String value, ValueCallback<Boolean> callback) {
        setCookie(url, value);
        if (callback != null) callback.onReceiveValue(true);
    }

    public String getCookie(String url) {
        Map<String, String> jar = cookies.get(hostOf(url));
        if (jar == null) return null;
        synchronized (jar) {
            if (jar.isEmpty()) return null;
            StringBuilder sb = new StringBuilder();
            for (Map.Entry<String, String> e : jar.entrySet()) {
                if (sb.length() > 0) sb.append("; ");
                sb.append(e.getKey()).append('=').append(e.getValue());
            }
            return sb.toString();
        }
    }

    public void removeAllCookies(ValueCallback<Boolean> callback) {
        cookies.clear();
        if (callback != null) callback.onReceiveValue(true);
    }

    @SuppressWarnings("deprecation")
    public void removeAllCookie() {
        cookies.clear();
    }

    public void removeSessionCookies(ValueCallback<Boolean> callback) {
        cookies.clear();
        if (callback != null) callback.onReceiveValue(true);
    }

    @SuppressWarnings("deprecation")
    public void removeSessionCookie() {
        cookies.clear();
    }

    public void removeExpiredCookie() {
    }

    public boolean hasCookies() {
        return !cookies.isEmpty();
    }

    public void flush() {
    }
}
