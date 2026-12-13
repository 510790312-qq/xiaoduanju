package android.net;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Desktop stub of android.net.Uri: lenient parsing like Android (parse never
 * throws on odd input), percent-decoding accessors, Builder support.
 * Unlike URLDecoder, '+' in a query value stays '+' (Android behaviour).
 */
public class Uri implements Comparable<Uri> {

    public static final Uri EMPTY = new Uri(null, null, null, null, null, null);

    private final String scheme;
    private final String authority;      // encoded, may be null
    private final String opaquePart;     // encoded, non-null only for opaque URIs
    private final String path;           // encoded
    private final String query;          // encoded
    private final String fragment;       // encoded

    private Uri(String scheme, String authority, String opaquePart, String path, String query, String fragment) {
        this.scheme = scheme;
        this.authority = authority;
        this.opaquePart = opaquePart;
        this.path = path;
        this.query = query;
        this.fragment = fragment;
    }

    public static Uri parse(String uriString) {
        if (uriString == null) throw new NullPointerException("uriString");
        String rest = uriString;
        String fragment = null;
        int hash = rest.indexOf('#');
        if (hash >= 0) {
            fragment = rest.substring(hash + 1);
            rest = rest.substring(0, hash);
        }
        String scheme = null;
        int colon = schemeEnd(rest);
        if (colon > 0) {
            scheme = rest.substring(0, colon);
            rest = rest.substring(colon + 1);
        }
        String query = null;
        int q = rest.indexOf('?');
        if (q >= 0) {
            query = rest.substring(q + 1);
            rest = rest.substring(0, q);
        }
        if (scheme != null && !rest.startsWith("/")) {
            // opaque URI like mailto:foo@bar
            return new Uri(scheme, null, rest, null, query, fragment);
        }
        String authority = null;
        String path = rest;
        if (rest.startsWith("//")) {
            int slash = rest.indexOf('/', 2);
            if (slash < 0) {
                authority = rest.substring(2);
                path = "";
            } else {
                authority = rest.substring(2, slash);
                path = rest.substring(slash);
            }
        }
        return new Uri(scheme, authority, null, path, query, fragment);
    }

    private static int schemeEnd(String s) {
        if (s.isEmpty() || !Character.isLetter(s.charAt(0))) return -1;
        for (int i = 1; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == ':') return i;
            if (!Character.isLetterOrDigit(c) && c != '+' && c != '-' && c != '.') return -1;
        }
        return -1;
    }

    public static Uri fromFile(File file) {
        String path = file.getAbsolutePath().replace(File.separatorChar, '/');
        if (!path.startsWith("/")) path = "/" + path;
        return new Uri("file", "", null, encode(path, "/"), null, null);
    }

    public static Uri withAppendedPath(Uri baseUri, String pathSegment) {
        return baseUri.buildUpon().appendEncodedPath(encode(pathSegment, null)).build();
    }

    // ------------------------------------------------------------------ accessors

    public boolean isOpaque() {
        return opaquePart != null;
    }

    public boolean isHierarchical() {
        return opaquePart == null;
    }

    public boolean isAbsolute() {
        return scheme != null;
    }

    public boolean isRelative() {
        return scheme == null;
    }

    public String getScheme() {
        return scheme;
    }

    public String getEncodedAuthority() {
        return authority;
    }

    public String getAuthority() {
        return decode(authority);
    }

    public String getEncodedUserInfo() {
        if (authority == null) return null;
        int at = authority.lastIndexOf('@');
        return at < 0 ? null : authority.substring(0, at);
    }

    public String getUserInfo() {
        return decode(getEncodedUserInfo());
    }

    public String getHost() {
        if (authority == null) return null;
        String hostPort = authority;
        int at = hostPort.lastIndexOf('@');
        if (at >= 0) hostPort = hostPort.substring(at + 1);
        if (hostPort.startsWith("[")) {
            int close = hostPort.indexOf(']');
            return close < 0 ? decode(hostPort) : decode(hostPort.substring(1, close));
        }
        int colon = hostPort.lastIndexOf(':');
        if (colon >= 0 && isDigits(hostPort.substring(colon + 1))) hostPort = hostPort.substring(0, colon);
        return hostPort.isEmpty() ? null : decode(hostPort);
    }

    public int getPort() {
        if (authority == null) return -1;
        String hostPort = authority;
        int at = hostPort.lastIndexOf('@');
        if (at >= 0) hostPort = hostPort.substring(at + 1);
        int colon = hostPort.startsWith("[") ? hostPort.indexOf(':', hostPort.indexOf(']')) : hostPort.lastIndexOf(':');
        if (colon < 0) return -1;
        String port = hostPort.substring(colon + 1);
        if (!isDigits(port) || port.isEmpty()) return -1;
        try {
            return Integer.parseInt(port);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static boolean isDigits(String s) {
        for (int i = 0; i < s.length(); i++) if (!Character.isDigit(s.charAt(i))) return false;
        return true;
    }

    public String getEncodedPath() {
        return path;
    }

    public String getPath() {
        return decode(path);
    }

    public String getEncodedQuery() {
        return query;
    }

    public String getQuery() {
        return decode(query);
    }

    public String getEncodedFragment() {
        return fragment;
    }

    public String getFragment() {
        return decode(fragment);
    }

    public String getEncodedSchemeSpecificPart() {
        if (opaquePart != null) return opaquePart;
        StringBuilder sb = new StringBuilder();
        if (authority != null) sb.append("//").append(authority);
        if (path != null) sb.append(path);
        if (query != null) sb.append('?').append(query);
        return sb.toString();
    }

    public String getSchemeSpecificPart() {
        return decode(getEncodedSchemeSpecificPart());
    }

    public List<String> getPathSegments() {
        if (path == null || path.isEmpty()) return Collections.emptyList();
        List<String> segments = new ArrayList<>();
        for (String segment : path.split("/")) {
            if (!segment.isEmpty()) segments.add(decode(segment));
        }
        return segments;
    }

    public String getLastPathSegment() {
        List<String> segments = getPathSegments();
        return segments.isEmpty() ? null : segments.get(segments.size() - 1);
    }

    public String getQueryParameter(String key) {
        if (query == null) return null;
        for (String pair : query.split("&")) {
            int eq = pair.indexOf('=');
            String name = eq < 0 ? pair : pair.substring(0, eq);
            if (key.equals(decode(name))) {
                return eq < 0 ? "" : decode(pair.substring(eq + 1));
            }
        }
        return null;
    }

    public Set<String> getQueryParameterNames() {
        Set<String> names = new LinkedHashSet<>();
        if (query != null) {
            for (String pair : query.split("&")) {
                int eq = pair.indexOf('=');
                names.add(decode(eq < 0 ? pair : pair.substring(0, eq)));
            }
        }
        return names;
    }

    public boolean getBooleanQueryParameter(String key, boolean defaultValue) {
        String value = getQueryParameter(key);
        if (value == null) return defaultValue;
        return !"false".equals(value) && !"0".equals(value);
    }

    public Uri normalizeScheme() {
        if (scheme == null || scheme.equals(scheme.toLowerCase())) return this;
        return new Uri(scheme.toLowerCase(), authority, opaquePart, path, query, fragment);
    }

    public Builder buildUpon() {
        Builder builder = new Builder();
        builder.scheme = scheme;
        builder.authority = authority;
        builder.opaquePart = opaquePart;
        builder.path = path;
        builder.query = query;
        builder.fragment = fragment;
        return builder;
    }

    @Override
    public String toString() {
        StringBuilder sb = new StringBuilder();
        if (scheme != null) sb.append(scheme).append(':');
        if (opaquePart != null) {
            sb.append(opaquePart);
        } else {
            if (authority != null) sb.append("//").append(authority);
            if (path != null) sb.append(path);
        }
        if (query != null) sb.append('?').append(query);
        if (fragment != null) sb.append('#').append(fragment);
        return sb.toString();
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof Uri && toString().equals(o.toString());
    }

    @Override
    public int hashCode() {
        return toString().hashCode();
    }

    @Override
    public int compareTo(Uri other) {
        return toString().compareTo(other.toString());
    }

    // ------------------------------------------------------------------ encode/decode

    public static String encode(String s) {
        return encode(s, null);
    }

    public static String encode(String s, String allow) {
        if (s == null) return null;
        StringBuilder sb = new StringBuilder();
        for (byte b : s.getBytes(StandardCharsets.UTF_8)) {
            int c = b & 0xff;
            if ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')
                    || c == '_' || c == '-' || c == '!' || c == '.' || c == '~' || c == '\'' || c == '(' || c == ')' || c == '*'
                    || (allow != null && allow.indexOf(c) >= 0)) {
                sb.append((char) c);
            } else {
                sb.append('%');
                sb.append(Character.toUpperCase(Character.forDigit(c >> 4, 16)));
                sb.append(Character.toUpperCase(Character.forDigit(c & 0xf, 16)));
            }
        }
        return sb.toString();
    }

    public static String decode(String s) {
        if (s == null) return null;
        ByteArrayOutputStream bytes = new ByteArrayOutputStream(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '%' && i + 2 < s.length()) {
                int hi = Character.digit(s.charAt(i + 1), 16);
                int lo = Character.digit(s.charAt(i + 2), 16);
                if (hi >= 0 && lo >= 0) {
                    bytes.write((hi << 4) + lo);
                    i += 2;
                    continue;
                }
            }
            byte[] encoded = String.valueOf(c).getBytes(StandardCharsets.UTF_8);
            bytes.write(encoded, 0, encoded.length);
        }
        return new String(bytes.toByteArray(), StandardCharsets.UTF_8);
    }

    // ------------------------------------------------------------------ Builder

    public static class Builder {
        private String scheme;
        private String authority;
        private String opaquePart;
        private String path;
        private String query;
        private String fragment;

        public Builder() {
        }

        public Builder scheme(String scheme) { this.scheme = scheme; return this; }
        public Builder authority(String authority) { this.authority = encode(authority, "@:[]"); this.opaquePart = null; return this; }
        public Builder encodedAuthority(String authority) { this.authority = authority; this.opaquePart = null; return this; }
        public Builder opaquePart(String opaquePart) { this.opaquePart = encode(opaquePart, null); return this; }
        public Builder encodedOpaquePart(String opaquePart) { this.opaquePart = opaquePart; return this; }
        public Builder path(String path) { this.path = encode(path, "/"); this.opaquePart = null; return this; }
        public Builder encodedPath(String path) { this.path = path; this.opaquePart = null; return this; }
        public Builder query(String query) { this.query = encode(query, "&="); return this; }
        public Builder encodedQuery(String query) { this.query = query; return this; }
        public Builder fragment(String fragment) { this.fragment = encode(fragment, null); return this; }
        public Builder encodedFragment(String fragment) { this.fragment = fragment; return this; }

        public Builder appendPath(String newSegment) {
            return appendEncodedPath(encode(newSegment, null));
        }

        public Builder appendEncodedPath(String newSegment) {
            String base = path == null ? "" : path;
            if (base.endsWith("/")) path = base + newSegment;
            else path = base + "/" + newSegment;
            opaquePart = null;
            return this;
        }

        public Builder appendQueryParameter(String key, String value) {
            String pair = encode(key, null) + "=" + encode(value, null);
            query = query == null || query.isEmpty() ? pair : query + "&" + pair;
            return this;
        }

        public Builder clearQuery() {
            query = null;
            return this;
        }

        public Uri build() {
            return new Uri(scheme, authority, opaquePart, path, query, fragment);
        }

        @Override
        public String toString() {
            return build().toString();
        }
    }
}
