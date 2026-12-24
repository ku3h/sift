package io.github.ku3h.sift.crawl;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Reads what a search engine needs from an HTML page: the title, the text a reader sees, the links, and whether the
 * page asks not to be indexed or followed.
 *
 * <p>It's hand-written and forgiving, the way browsers are: tags needn't be closed or in lower case, attribute values
 * needn't be quoted, and a stray {@code <} is just text. Scripts, styles, comments and the contents of
 * {@code <template>}, {@code <svg>}, {@code <math>} and {@code <select>} are left out. Block elements (paragraphs,
 * headings, list items, table cells and so on) end a line, so their words never run together, and runs of white space
 * become one space. Character references are decoded: numeric ones, and the named ones pages actually use (the
 * Latin-1 set, punctuation, arrows, Greek letters). It doesn't build a tree, so it can't know about CSS that hides
 * an element, and it doesn't need to.
 */
public final class HtmlParser {
    /** Elements whose content is raw text that's never shown, read up to their end tag. */
    private static final Set<String> RAW_TEXT = Set.of("script", "style", "xmp", "iframe", "noembed", "noframes",
            "noscript", "textarea");
    /** Elements whose content is markup that isn't shown as text. */
    private static final Set<String> HIDDEN = Set.of("template", "svg", "math", "select", "datalist");
    /** HTML start tags that end an {@code <svg>} or {@code <math>} left open, as browsers do. */
    private static final Set<String> BREAKS_OUT = Set.of("b", "big", "blockquote", "body", "br", "center", "code",
            "dd", "div", "dl", "dt", "em", "embed", "h1", "h2", "h3", "h4", "h5", "h6", "head", "hr", "i", "img", "li",
            "listing", "menu", "meta", "nobr", "ol", "p", "pre", "ruby", "s", "small", "span", "strong", "strike",
            "sub", "sup", "table", "tt", "u", "ul", "var");
    /** Elements that start and end a line of text. */
    private static final Set<String> BLOCK = Set.of("address", "article", "aside", "blockquote", "body", "br",
            "caption", "center", "dd", "details", "dialog", "div", "dl", "dt", "fieldset", "figcaption", "figure",
            "footer", "form", "h1", "h2", "h3", "h4", "h5", "h6", "head", "header", "hgroup", "hr", "html", "legend",
            "li", "main", "menu", "nav", "ol", "p", "pre", "section", "summary", "table", "tbody", "td", "tfoot", "th",
            "thead", "tr", "ul");

    private static final Map<String, Integer> ENTITIES = new HashMap<>();
    /** Named references that browsers decode even without their semicolon. */
    private static final Set<String> LEGACY = new java.util.HashSet<>();
    /** What numeric references 0x80 to 0x9F mean: windows-1252's characters, as HTML says. Zero means unchanged. */
    private static final int[] WINDOWS_1252 = {
        0x20AC, 0, 0x201A, 0x0192, 0x201E, 0x2026, 0x2020, 0x2021, 0x02C6, 0x2030, 0x0160, 0x2039, 0x0152, 0, 0x017D, 0,
        0, 0x2018, 0x2019, 0x201C, 0x201D, 0x2022, 0x2013, 0x2014, 0x02DC, 0x2122, 0x0161, 0x203A, 0x0153, 0, 0x017E,
        0x0178,
    };

    static {
        String latin1 = "nbsp iexcl cent pound curren yen brvbar sect uml copy ordf laquo not shy reg macr deg plusmn "
                + "sup2 sup3 acute micro para middot cedil sup1 ordm raquo frac14 frac12 frac34 iquest Agrave Aacute "
                + "Acirc Atilde Auml Aring AElig Ccedil Egrave Eacute Ecirc Euml Igrave Iacute Icirc Iuml ETH Ntilde "
                + "Ograve Oacute Ocirc Otilde Ouml times Oslash Ugrave Uacute Ucirc Uuml Yacute THORN szlig agrave "
                + "aacute acirc atilde auml aring aelig ccedil egrave eacute ecirc euml igrave iacute icirc iuml eth "
                + "ntilde ograve oacute ocirc otilde ouml divide oslash ugrave uacute ucirc uuml yacute thorn yuml";
        String[] names = latin1.split(" ");
        if (names.length != 96) throw new AssertionError("the Latin-1 references should cover 160 to 255");
        for (int i = 0; i < names.length; i++) ENTITIES.put(names[i], 160 + i);
        LEGACY.addAll(List.of(names));
        Object[] more = {
            "quot", 34, "amp", 38, "apos", 39, "lt", 60, "gt", 62, "QUOT", 34, "AMP", 38, "LT", 60, "GT", 62,
            "COPY", 169, "REG", 174, "OElig", 338, "oelig", 339, "Scaron", 352, "scaron", 353, "Yuml", 376,
            "fnof", 402, "circ", 710, "tilde", 732, "ensp", 8194, "emsp", 8195, "thinsp", 8201, "zwnj", 8204,
            "zwj", 8205, "lrm", 8206, "rlm", 8207, "ndash", 8211, "mdash", 8212, "lsquo", 8216, "rsquo", 8217,
            "sbquo", 8218, "ldquo", 8220, "rdquo", 8221, "bdquo", 8222, "dagger", 8224, "Dagger", 8225, "bull", 8226,
            "hellip", 8230, "permil", 8240, "prime", 8242, "Prime", 8243, "lsaquo", 8249, "rsaquo", 8250,
            "oline", 8254, "frasl", 8260, "euro", 8364, "trade", 8482, "larr", 8592, "uarr", 8593, "rarr", 8594,
            "darr", 8595, "harr", 8596, "minus", 8722, "lowast", 8727, "radic", 8730, "infin", 8734, "asymp", 8776,
            "ne", 8800, "equiv", 8801, "le", 8804, "ge", 8805, "spades", 9824, "clubs", 9827, "hearts", 9829,
            "diams", 9830, "star", 9734, "starf", 9733, "check", 10003, "cross", 10007, "thetasym", 977,
            "upsih", 978, "piv", 982, "sigmaf", 962,
        };
        for (int i = 0; i < more.length; i += 2) ENTITIES.put((String) more[i], (Integer) more[i + 1]);
        LEGACY.addAll(List.of("quot", "amp", "lt", "gt", "QUOT", "AMP", "LT", "GT", "COPY", "REG"));
        String greek = "Alpha Beta Gamma Delta Epsilon Zeta Eta Theta Iota Kappa Lambda Mu Nu Xi Omicron Pi Rho - "
                + "Sigma Tau Upsilon Phi Chi Psi Omega";
        String[] letters = greek.split(" ");
        for (int i = 0; i < letters.length; i++) {
            if (letters[i].equals("-")) continue; // there's no capital final sigma
            ENTITIES.put(letters[i], 913 + i);
            ENTITIES.put(letters[i].toLowerCase(Locale.ROOT), 945 + i);
        }
    }

    private final String html;
    private final Url url;
    private int pos;
    private final StringBuilder text = new StringBuilder();
    private boolean space; // white space since the last character of text
    private boolean newline; // a line ends before the next character of text
    private String title;
    private boolean titleUnclosed; // once a title has no end tag, later ones don't look for theirs: no rescanning
    private String baseHref;
    private final List<String> hrefs = new ArrayList<>();
    private String hiddenTag; // the element whose content is being left out, if any
    private int hidden; // how deep inside it
    private boolean noIndex;
    private boolean noFollow;

    private HtmlParser(String html, Url url) {
        this.html = html;
        this.url = url;
    }

    /** Reads a page that came from this address, which its relative links are resolved against. */
    public static HtmlPage parse(String html, Url url) {
        return new HtmlParser(html, url).run();
    }

    private HtmlPage run() {
        int n = html.length();
        while (pos < n) {
            int lt = html.indexOf('<', pos);
            int end = lt < 0 ? n : lt;
            addText(pos, end);
            pos = end;
            if (lt >= 0) markup();
        }
        Url base = baseHref == null ? url : url.tryResolve(baseHref);
        if (base == null) base = url;
        Set<Url> links = new LinkedHashSet<>();
        for (String href : hrefs) {
            Url link = base.tryResolve(href);
            if (link != null) links.add(link);
        }
        return new HtmlPage(title == null ? "" : title, text.toString(), new ArrayList<>(links), noIndex, noFollow);
    }

    /** Reads the markup starting at the {@code <} at {@code pos}. */
    private void markup() {
        int n = html.length();
        if (html.startsWith("<!--", pos)) {
            int end = html.indexOf("-->", pos + 4);
            pos = end < 0 ? n : end + 3;
            return;
        }
        char next = pos + 1 < n ? html.charAt(pos + 1) : 0;
        if (next == '!' || next == '?') { // a doctype, or something browsers treat as a comment
            skipPast('>');
        } else if (next == '/') {
            char first = pos + 2 < n ? html.charAt(pos + 2) : 0;
            if (isAsciiLetter(first)) {
                pos += 2;
                String name = tagName();
                skipPast('>');
                endTag(name);
            } else {
                skipPast('>');
            }
        } else if (isAsciiLetter(next)) {
            pos++;
            String name = tagName();
            Map<String, String> attributes = attributes();
            startTag(name, attributes);
        } else {
            addText(pos, pos + 1); // a "<" that starts no tag is text
            pos++;
        }
    }

    private void startTag(String name, Map<String, String> attributes) {
        if (RAW_TEXT.contains(name)) {
            rawText(name, true);
            return;
        }
        if (name.equals("title") && !titleUnclosed) {
            String content = rawText("title", false);
            if (content == null) titleUnclosed = true;
            else if (hidden == 0 && title == null) title = collapse(decode(content, false));
            return;
        }
        if (hidden > 0) {
            if (name.equals(hiddenTag)) {
                hidden++;
                return;
            }
            boolean foreign = hiddenTag.equals("svg") || hiddenTag.equals("math");
            if (!foreign || !BREAKS_OUT.contains(name)) return;
            hidden = 0;
            hiddenTag = null;
        }
        if (HIDDEN.contains(name)) {
            hiddenTag = name;
            hidden = 1;
            return;
        }
        if (BLOCK.contains(name)) newline = true;
        switch (name) {
            case "a", "area" -> {
                String href = attributes.get("href");
                if (href != null && !hasToken(attributes.get("rel"), "nofollow")) hrefs.add(href);
            }
            case "base" -> {
                if (baseHref == null) baseHref = attributes.get("href");
            }
            case "meta" -> {
                String metaName = attributes.get("name");
                if (metaName != null && metaName.trim().equalsIgnoreCase("robots")) {
                    String content = attributes.getOrDefault("content", "");
                    boolean none = hasToken(content, "none");
                    noIndex |= none || hasToken(content, "noindex");
                    noFollow |= none || hasToken(content, "nofollow");
                }
            }
            default -> { }
        }
    }

    private void endTag(String name) {
        if (hidden > 0) {
            if (name.equals(hiddenTag) && --hidden == 0) hiddenTag = null;
            return;
        }
        if (BLOCK.contains(name)) newline = true;
    }

    /**
     * Reads up to the element's end tag and returns what came before it. If there's no end tag, a script or style
     * takes the rest of the page ({@code toEnd}), as in a browser, while a title is taken as empty, so the page's text
     * isn't lost to a typo.
     */
    private String rawText(String name, boolean toEnd) {
        int n = html.length();
        int from = pos;
        for (int i = pos; ; ) {
            int lt = html.indexOf("</", i);
            if (lt < 0) {
                if (!toEnd) return null;
                pos = n;
                return html.substring(from);
            }
            int after = lt + 2 + name.length();
            if (html.regionMatches(true, lt + 2, name, 0, name.length())
                    && (after >= n || isSpace(html.charAt(after)) || html.charAt(after) == '/' || html.charAt(after) == '>')) {
                pos = after;
                skipPast('>');
                return html.substring(from, lt);
            }
            i = lt + 2;
        }
    }

    private String tagName() {
        int start = pos;
        int n = html.length();
        while (pos < n && !isSpace(html.charAt(pos)) && html.charAt(pos) != '/' && html.charAt(pos) != '>') pos++;
        return html.substring(start, pos).toLowerCase(Locale.ROOT);
    }

    /** Reads a start tag's attributes and its closing {@code >}. The first of two with the same name wins. */
    private Map<String, String> attributes() {
        Map<String, String> attributes = new HashMap<>();
        int n = html.length();
        while (pos < n) {
            char c = html.charAt(pos);
            if (c == '>') {
                pos++;
                break;
            }
            if (isSpace(c) || c == '/') {
                pos++;
                continue;
            }
            int start = pos++;
            while (pos < n && !isSpace(html.charAt(pos)) && "/>=".indexOf(html.charAt(pos)) < 0) pos++;
            String name = html.substring(start, pos).toLowerCase(Locale.ROOT);
            while (pos < n && isSpace(html.charAt(pos))) pos++;
            String value = "";
            if (pos < n && html.charAt(pos) == '=') {
                pos++;
                while (pos < n && isSpace(html.charAt(pos))) pos++;
                if (pos < n && (html.charAt(pos) == '"' || html.charAt(pos) == '\'')) {
                    char quote = html.charAt(pos++);
                    int end = html.indexOf(quote, pos);
                    if (end < 0) end = n;
                    value = decode(html.substring(pos, end), true);
                    pos = Math.min(n, end + 1);
                } else {
                    int valueStart = pos;
                    while (pos < n && !isSpace(html.charAt(pos)) && html.charAt(pos) != '>') pos++;
                    value = decode(html.substring(valueStart, pos), true);
                }
            }
            attributes.putIfAbsent(name, value);
        }
        return attributes;
    }

    private void skipPast(char c) {
        int end = html.indexOf(c, pos);
        pos = end < 0 ? html.length() : end + 1;
    }

    private void addText(int from, int to) {
        if (hidden > 0 || from >= to) return;
        String decoded = decode(html.substring(from, to), false);
        for (int i = 0; i < decoded.length(); i++) {
            char c = decoded.charAt(i);
            if (Character.isWhitespace(c) || c == '\u00a0') {
                space = true;
                continue;
            }
            if (!text.isEmpty()) {
                if (newline) text.append('\n');
                else if (space) text.append(' ');
            }
            newline = false;
            space = false;
            text.append(c);
        }
    }

    /** Decodes character references, as in text, or as in an attribute value, where fewer are decoded. */
    static String decode(String s, boolean attribute) {
        int amp = s.indexOf('&');
        if (amp < 0) return s;
        StringBuilder out = new StringBuilder(s.length());
        out.append(s, 0, amp);
        for (int i = amp; i < s.length(); ) {
            char c = s.charAt(i);
            int used = c == '&' ? reference(s, i, attribute, out) : 0;
            if (used == 0) {
                out.append(c);
                i++;
            } else {
                i += used;
            }
        }
        return out.toString();
    }

    /** Decodes the reference at {@code at} into {@code out}, returning how many characters it took, or 0 if none. */
    private static int reference(String s, int at, boolean attribute, StringBuilder out) {
        int n = s.length();
        int i = at + 1;
        if (i < n && s.charAt(i) == '#') {
            i++;
            int radix = i < n && (s.charAt(i) == 'x' || s.charAt(i) == 'X') ? 16 : 10;
            if (radix == 16) i++;
            int start = i;
            long value = 0;
            while (i < n && Character.digit(s.charAt(i), radix) >= 0) {
                value = Math.min(value * radix + Character.digit(s.charAt(i), radix), 0x110000);
                i++;
            }
            if (i == start) return 0;
            if (i < n && s.charAt(i) == ';') i++;
            out.appendCodePoint(codePoint((int) value));
            return i - at;
        }
        int start = i;
        while (i < n && i - start < 32 && isAsciiLetterOrDigit(s.charAt(i))) i++;
        if (i == start) return 0;
        Integer value = i < n && s.charAt(i) == ';' ? ENTITIES.get(s.substring(start, i)) : null;
        if (value != null) {
            out.appendCodePoint(value);
            return i + 1 - at;
        }
        // Without a semicolon, the longest legacy name at the start counts ("&copy2026", "&ampx"), except in an
        // attribute value when a letter, digit or "=" follows it, so links like "?a=1&copy=2" keep their text.
        for (int end = i; end > start; end--) {
            String name = s.substring(start, end);
            if (!LEGACY.contains(name)) continue;
            if (attribute && end < n && (isAsciiLetterOrDigit(s.charAt(end)) || s.charAt(end) == '=')) return 0;
            out.appendCodePoint(ENTITIES.get(name));
            return end - at;
        }
        return 0;
    }

    /** What a numeric reference stands for, with the replacements HTML makes for ones that can't be characters. */
    private static int codePoint(int value) {
        if (value == 0 || value > 0x10FFFF || value >= 0xD800 && value <= 0xDFFF) return 0xFFFD;
        if (value >= 0x80 && value <= 0x9F && WINDOWS_1252[value - 0x80] != 0) return WINDOWS_1252[value - 0x80];
        return value;
    }

    private static boolean hasToken(String list, String token) {
        if (list == null) return false;
        for (String part : list.split("[\\s,]+")) {
            if (part.equalsIgnoreCase(token)) return true;
        }
        return false;
    }

    private static String collapse(String s) {
        return s.replaceAll("[\\s\\u00a0]+", " ").strip();
    }

    private static boolean isSpace(char c) {
        return c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == '\f';
    }

    private static boolean isAsciiLetter(char c) {
        return c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z';
    }

    private static boolean isAsciiLetterOrDigit(char c) {
        return isAsciiLetter(c) || c >= '0' && c <= '9';
    }
}
