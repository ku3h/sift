package io.github.ku3h.sift.crawl;

import java.net.IDN;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A web address in one canonical form, so two spellings of the same page compare equal.
 *
 * <p>Parsing and resolving follow RFC 3986, and so does normalizing (its section 6): the scheme and host in lower
 * case, no default port, no {@code .} or {@code ..} segments, percent-escapes in one form (unreserved characters
 * decoded, the rest in upper case, anything not allowed escaped), an empty path as {@code /}, and no fragment. It goes
 * a little further, as crawlers do: user names and passwords are dropped, tracking parameters such as
 * {@code utm_source} are taken out of the query, and an international host name is put in its ASCII form. It's also
 * as forgiving as a browser of what pages actually contain: spaces around a link, line breaks inside it, and
 * backslashes for slashes.
 *
 * <p>Only http and https addresses parse. Anything else (mailto:, javascript:, ftp:, a relative path on its own) is
 * refused, and so is an address longer than {@link #MAX_LENGTH} characters, which is usually a crawler trap.
 */
public final class Url {
    /** The longest address kept, in characters. */
    public static final int MAX_LENGTH = 2048;

    // RFC 3986, appendix B, without the fragment, which is never kept.
    private static final Pattern PARTS = Pattern.compile("(?:([^:/?#]+):)?(?://([^/?#]*))?([^?#]*)(?:\\?([^#]*))?(?:#.*)?",
            Pattern.DOTALL);
    private static final Pattern RELATIVE = Pattern.compile("([^?#]*)(?:\\?([^#]*))?(?:#.*)?", Pattern.DOTALL);
    private static final Pattern SCHEME = Pattern.compile("[A-Za-z][A-Za-z0-9+.-]*");
    private static final char[] HEX = "0123456789ABCDEF".toCharArray();

    private final String scheme;
    private final String host;
    private final int port; // -1 for the scheme's default
    private final String path;
    private final String query; // null if none
    private final String text;

    private Url(String scheme, String host, int port, String path, String query) {
        this.scheme = scheme;
        this.host = host;
        this.port = port;
        this.path = path;
        this.query = query;
        this.text = scheme + "://" + host + (port < 0 ? "" : ":" + port) + path + (query == null ? "" : "?" + query);
    }

    /** Parses an absolute http or https address. */
    public static Url parse(String text) {
        Url url = tryParse(text);
        if (url == null) throw new IllegalArgumentException("not an http or https address: " + text);
        return url;
    }

    /** Parses an absolute http or https address, or returns null if it isn't one. */
    public static Url tryParse(String text) {
        Parts parts = Parts.of(text);
        if (parts == null || parts.scheme == null) return null;
        return parts.authority == null || parts.authority.isEmpty() ? withoutSlashes(parts)
                : build(parts.scheme, parts.authority, parts.path, parts.query);
    }

    /** The address a link on this page points to. */
    public Url resolve(String reference) {
        Url url = tryResolve(reference);
        if (url == null) throw new IllegalArgumentException("not a link to an http or https address: " + reference);
        return url;
    }

    /** The address a link on this page points to, or null if it doesn't point to an http or https address. */
    public Url tryResolve(String reference) {
        Parts ref = Parts.of(reference);
        if (ref == null) return null;
        // RFC 3986, section 5.2.2, read as browsers read it: "http:page" from an http page is relative, and
        // "http:example.com" from any other page is the host example.com.
        if (ref.scheme != null && (ref.authority != null || !ref.scheme.equals(scheme))) {
            return ref.authority == null || ref.authority.isEmpty() ? withoutSlashes(ref)
                    : build(ref.scheme, ref.authority, ref.path, ref.query);
        }
        if (ref.authority != null) return build(scheme, ref.authority, ref.path, ref.query);
        String targetPath;
        String targetQuery = ref.query;
        if (ref.path.isEmpty()) {
            targetPath = path;
            if (targetQuery == null) targetQuery = query;
        } else if (ref.path.startsWith("/")) {
            targetPath = ref.path;
        } else {
            targetPath = path.substring(0, path.lastIndexOf('/') + 1) + ref.path; // path always starts with '/'
        }
        return build(scheme, authority(), targetPath, targetQuery);
    }

    /** {@code http} or {@code https}. */
    public String scheme() {
        return scheme;
    }

    /** The host name in lower case, in its ASCII form, or an IPv6 address in brackets. */
    public String host() {
        return host;
    }

    /** The port, the scheme's default included. */
    public int port() {
        return port >= 0 ? port : scheme.equals("https") ? 443 : 80;
    }

    /** Scheme, host and port: whose server this is. A crawler is polite to each origin on its own. */
    public String origin() {
        return scheme + "://" + authority();
    }

    /** The path, starting with {@code /}, and the query if there is one: what {@code robots.txt} rules match. */
    public String pathAndQuery() {
        return query == null ? path : path + "?" + query;
    }

    private String authority() {
        return port < 0 ? host : host + ":" + port;
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof Url url && url.text.equals(text);
    }

    @Override
    public int hashCode() {
        return text.hashCode();
    }

    @Override
    public String toString() {
        return text;
    }

    /** An address or link split into its parts, as RFC 3986 reads it. */
    private record Parts(String scheme, String authority, String path, String query) {
        static Parts of(String text) {
            String cleaned = clean(text);
            if (cleaned.length() > MAX_LENGTH) return null;
            Matcher m = PARTS.matcher(cleaned);
            if (!m.matches()) return null;
            String scheme = m.group(1);
            if (scheme != null && !SCHEME.matcher(scheme).matches()) {
                // Not a scheme after all ("my page:2.html"), so the whole thing is a relative path, as browsers read it.
                Matcher relative = RELATIVE.matcher(cleaned);
                return relative.matches() ? new Parts(null, null, relative.group(1), relative.group(2)) : null;
            }
            return new Parts(scheme == null ? null : scheme.toLowerCase(Locale.ROOT), m.group(2), m.group(3), m.group(4));
        }
    }

    /**
     * What browsers do to an address before parsing it: drop spaces and control characters from both ends, tabs and
     * line breaks from anywhere, and read backslashes before the query as slashes.
     */
    static String clean(String text) {
        int start = 0;
        int end = text.length();
        while (start < end && text.charAt(start) <= ' ') start++;
        while (end > start && text.charAt(end - 1) <= ' ') end--;
        StringBuilder out = new StringBuilder(end - start);
        boolean inQuery = false;
        for (int i = start; i < end; i++) {
            char c = text.charAt(i);
            if (c == '\t' || c == '\n' || c == '\r') continue;
            if (c == '?' || c == '#') inQuery = true;
            out.append(c == '\\' && !inQuery ? '/' : c);
        }
        return out.toString();
    }

    /** An address written without its two slashes ("http:example.com/a", "http:///example.com"), as browsers read it. */
    private static Url withoutSlashes(Parts parts) {
        int start = 0;
        while (start < parts.path.length() && parts.path.charAt(start) == '/') start++;
        String rest = parts.path.substring(start);
        int slash = rest.indexOf('/');
        String authority = slash < 0 ? rest : rest.substring(0, slash);
        return build(parts.scheme, authority, slash < 0 ? "" : rest.substring(slash), parts.query);
    }

    /** Puts the parts together in canonical form, or returns null if they don't make an http or https address. */
    private static Url build(String scheme, String authority, String rawPath, String rawQuery) {
        if (!scheme.equals("http") && !scheme.equals("https")) return null;
        String hostAndPort = authority.substring(authority.lastIndexOf('@') + 1); // user name and password dropped
        String host;
        String portText;
        if (hostAndPort.startsWith("[")) {
            int close = hostAndPort.indexOf(']');
            if (close < 0) return null;
            host = hostAndPort.substring(0, close + 1).toLowerCase(Locale.ROOT);
            if (!host.matches("\\[[0-9a-f:.]+]")) return null;
            String rest = hostAndPort.substring(close + 1);
            if (!rest.isEmpty() && !rest.startsWith(":")) return null;
            portText = rest.isEmpty() ? "" : rest.substring(1);
        } else {
            int colon = hostAndPort.lastIndexOf(':');
            host = colon < 0 ? hostAndPort : hostAndPort.substring(0, colon);
            portText = colon < 0 ? "" : hostAndPort.substring(colon + 1);
            host = asciiHost(host);
            if (host == null) return null;
        }
        int port = -1;
        if (!portText.isEmpty()) {
            if (!portText.matches("[0-9]{1,5}")) return null;
            port = Integer.parseInt(portText);
            if (port < 1 || port > 65535) return null;
            if (port == (scheme.equals("https") ? 443 : 80)) port = -1;
        }
        String path = removeDotSegments(normalizeEscapes(rawPath, false));
        if (path.isEmpty()) path = "/";
        if (!path.startsWith("/")) return null;
        String query = rawQuery == null ? null : withoutTracking(normalizeEscapes(rawQuery, true));
        Url url = new Url(scheme, host, port, path, query);
        return url.text.length() > MAX_LENGTH ? null : url;
    }

    /** The host in lower case and ASCII, without a trailing dot, or null if it isn't a usable host name. */
    private static String asciiHost(String host) {
        if (host.endsWith(".")) host = host.substring(0, host.length() - 1);
        if (host.isEmpty() || host.length() > 253) return null;
        for (int i = 0; i < host.length(); i++) {
            if (host.charAt(i) > 0x7f) {
                try {
                    host = IDN.toASCII(host, IDN.ALLOW_UNASSIGNED);
                } catch (IllegalArgumentException e) {
                    return null;
                }
                break;
            }
        }
        host = host.toLowerCase(Locale.ROOT);
        if (!host.matches("[a-z0-9_-]+(?:\\.[a-z0-9_-]+)*")) return null;
        return host;
    }

    /**
     * Puts percent-escapes in one form: escapes of unreserved characters decoded, the rest in upper case, and
     * characters that aren't allowed (spaces, quotes, anything outside ASCII as UTF-8) escaped. A lone {@code %}
     * becomes {@code %25}.
     */
    static String normalizeEscapes(String part, boolean query) {
        byte[] bytes = part.getBytes(StandardCharsets.UTF_8);
        StringBuilder out = new StringBuilder(bytes.length + 8);
        for (int i = 0; i < bytes.length; i++) {
            int b = bytes[i] & 0xff;
            if (b == '%') {
                int value = i + 2 < bytes.length ? hexValue(bytes[i + 1], bytes[i + 2]) : -1;
                if (value < 0) {
                    out.append("%25");
                } else {
                    if (isUnreserved(value)) out.append((char) value);
                    else escape(out, value);
                    i += 2;
                }
            } else if (isUnreserved(b) || isAllowed(b, query)) {
                out.append((char) b);
            } else {
                escape(out, b);
            }
        }
        return out.toString();
    }

    private static int hexValue(byte high, byte low) {
        int h = Character.digit(high, 16);
        int l = Character.digit(low, 16);
        return h < 0 || l < 0 ? -1 : h << 4 | l;
    }

    private static void escape(StringBuilder out, int b) {
        out.append('%').append(HEX[b >> 4]).append(HEX[b & 15]);
    }

    private static boolean isUnreserved(int c) {
        return c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9' || c == '-' || c == '.' || c == '_'
                || c == '~';
    }

    /** Sub-delimiters, {@code :}, {@code @} and {@code /}, as RFC 3986 allows in a path, and {@code ?} in a query. */
    private static boolean isAllowed(int c, boolean query) {
        return "!$&'()*+,;=:@/".indexOf(c) >= 0 || query && c == '?';
    }

    /** The query without parameters that only track where a visitor came from, or null if nothing is left. */
    private static String withoutTracking(String query) {
        StringBuilder out = new StringBuilder(query.length());
        for (String parameter : query.split("&", -1)) {
            if (parameter.isEmpty()) continue;
            String name = parameter.substring(0, parameter.indexOf('=') < 0 ? parameter.length() : parameter.indexOf('='))
                    .toLowerCase(Locale.ROOT);
            if (name.startsWith("utm_") || name.equals("fbclid") || name.equals("gclid") || name.equals("msclkid")) continue;
            if (!out.isEmpty()) out.append('&');
            out.append(parameter);
        }
        return out.isEmpty() ? null : out.toString();
    }

    /** RFC 3986, section 5.2.4: takes out {@code .} and {@code ..} segments. */
    static String removeDotSegments(String path) {
        StringBuilder out = new StringBuilder(path.length());
        int i = 0;
        int n = path.length();
        while (i < n) {
            if (path.startsWith("../", i)) {
                i += 3;
            } else if (path.startsWith("./", i)) {
                i += 2;
            } else if (path.startsWith("/./", i)) {
                i += 2;
            } else if (path.startsWith("/.", i) && i + 2 == n) {
                out.append('/');
                i = n;
            } else if (path.startsWith("/../", i)) {
                out.setLength(Math.max(0, out.lastIndexOf("/")));
                i += 3;
            } else if (path.startsWith("/..", i) && i + 3 == n) {
                out.setLength(Math.max(0, out.lastIndexOf("/")));
                out.append('/');
                i = n;
            } else if (path.startsWith(".", i) && i + 1 == n || path.startsWith("..", i) && i + 2 == n) {
                i = n;
            } else {
                int next = path.indexOf('/', path.charAt(i) == '/' ? i + 1 : i);
                if (next < 0) next = n;
                out.append(path, i, next);
                i = next;
            }
        }
        return out.toString();
    }
}
