package io.github.ku3h.sift.server;

import static java.nio.charset.StandardCharsets.UTF_8;

import io.github.ku3h.sift.search.Snippet;
import java.net.URLEncoder;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.Locale;

/**
 * The search page, built on the server, so it works without JavaScript. Everything taken from a page or a query is
 * escaped, and the page's Content-Security-Policy allows nothing but its own style sheet, named by its hash.
 */
final class SearchPage {
    private static final String STYLE = """
            :root { color-scheme: light dark; --ink: #1c1d1f; --muted: #5d6167; --link: #1946c7; --mark: #ffe98f;
              --line: #e2e3e6; --page: #ffffff; --error: #b3261e; }
            @media (prefers-color-scheme: dark) {
              :root { --ink: #e7e8ea; --muted: #a3a7ad; --link: #8cb0ff; --mark: #6b5800; --line: #2d2f33;
                --page: #131416; --error: #ff8a80; }
            }
            * { box-sizing: border-box; }
            body { margin: 0; background: var(--page); color: var(--ink);
              font: 16px/1.55 system-ui, -apple-system, "Segoe UI", Roboto, sans-serif; }
            main { max-width: 44rem; margin: 0 auto; padding: 2rem 1.25rem 4rem; }
            form { display: flex; gap: .5rem; align-items: center; }
            .name { font-weight: 700; font-size: 1.25rem; color: var(--ink); text-decoration: none; margin-right: .25rem; }
            input { flex: 1; min-width: 0; font: inherit; padding: .55rem .8rem; border: 1px solid var(--line);
              border-radius: .5rem; background: transparent; color: inherit; }
            input:focus { outline: 2px solid var(--link); outline-offset: 1px; }
            button { font: inherit; padding: .55rem 1rem; border: 0; border-radius: .5rem; background: var(--link);
              color: var(--page); cursor: pointer; }
            .status { color: var(--muted); font-size: .875rem; margin: 1.25rem 0 0; }
            .error { color: var(--error); }
            ol { list-style: none; padding: 0; margin: 1rem 0 0; }
            li { padding: 1rem 0; border-top: 1px solid var(--line); }
            h2 { font-size: 1.125rem; font-weight: 600; margin: 0; overflow-wrap: anywhere; }
            h2 a { color: var(--link); text-decoration: none; }
            h2 a:hover { text-decoration: underline; }
            .url { color: var(--muted); font-size: .8125rem; margin: .125rem 0 .375rem; overflow-wrap: anywhere; }
            .snippet { margin: 0; overflow-wrap: anywhere; }
            mark { background: var(--mark); color: inherit; border-radius: .2em; padding: 0 .1em; }
            nav { display: flex; justify-content: space-between; margin-top: 1.5rem; }
            nav a { color: var(--link); }
            .hidden { position: absolute; width: 1px; height: 1px; overflow: hidden; clip-path: inset(50%); white-space: nowrap; }
            """;

    /** What the Content-Security-Policy header says: nothing may load but the style sheet above. */
    static final String POLICY = "default-src 'none'; style-src '" + hash(STYLE) + "'; img-src data:; "
            + "form-action 'self'; base-uri 'none'; frame-ancestors 'none'";

    private SearchPage() {
    }

    /** The page, empty or with an answer or a mistake to show. Any of the three may be null. */
    static String render(String query, SearchServer.Answer answer, String error) {
        StringBuilder html = new StringBuilder(4096);
        String title = query == null || query.isBlank() ? "Sift" : query + " - Sift";
        html.append("<!doctype html>\n<html lang=\"en\">\n<head>\n<meta charset=\"utf-8\">\n")
                .append("<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">\n")
                .append("<link rel=\"icon\" href=\"data:,\">\n")
                .append("<title>").append(escape(title)).append("</title>\n")
                .append("<style>").append(STYLE).append("</style>\n</head>\n<body>\n<main>\n")
                .append("<form role=\"search\" action=\"/\" method=\"get\">\n")
                .append("<a class=\"name\" href=\"/\">Sift</a>\n")
                .append("<label class=\"hidden\" for=\"q\">Search</label>\n")
                .append("<input id=\"q\" name=\"q\" type=\"search\" maxlength=\"").append(SearchServer.MAX_QUERY)
                .append("\" autocomplete=\"off\" value=\"").append(escape(query == null ? "" : query)).append('"')
                .append(answer == null && error == null ? " autofocus" : "").append(">\n")
                .append("<button type=\"submit\">Search</button>\n</form>\n");
        if (error != null) {
            html.append("<p class=\"status error\" role=\"alert\">").append(escape(error)).append("</p>\n");
        } else if (answer != null) {
            results(html, answer);
        }
        html.append("</main>\n</body>\n</html>\n");
        return html.toString();
    }

    private static void results(StringBuilder html, SearchServer.Answer answer) {
        int total = answer.total();
        String count = !answer.exact() ? String.format(Locale.ROOT, "At least %,d pages", total)
                : total == 1 ? "1 page" : String.format(Locale.ROOT, "%,d pages", total);
        double millis = (answer.searchNanos() + answer.snippetNanos()) / 1e6;
        if (total == 0) {
            html.append("<p class=\"status\">No pages match <strong>").append(escape(answer.query()))
                    .append("</strong>.</p>\n");
            return;
        }
        html.append("<p class=\"status\">").append(count).append(String.format(Locale.ROOT, ", in %.1f ms", millis));
        if (answer.offset() > 0) html.append(String.format(Locale.ROOT, " (from %,d)", answer.offset() + 1));
        html.append("</p>\n");
        if (answer.found().isEmpty()) {
            html.append("<p class=\"status\">That's past the last of them.</p>\n");
        } else {
            html.append("<ol>\n");
            for (SearchServer.Found found : answer.found()) {
                String name = found.title().isBlank() ? found.url() : found.title();
                html.append("<li>\n<h2>");
                if (isWebAddress(found.url())) {
                    html.append("<a href=\"").append(escape(found.url())).append("\">").append(escape(name)).append("</a>");
                } else {
                    html.append(escape(name)); // only web addresses become links: never javascript: or the like
                }
                html.append("</h2>\n<p class=\"url\">").append(escape(found.url())).append("</p>\n<p class=\"snippet\">");
                snippet(html, found.snippet());
                html.append("</p>\n</li>\n");
            }
            html.append("</ol>\n");
        }
        int size = answer.limit();
        boolean previous = answer.offset() > 0;
        boolean next = answer.more() && answer.offset() + size <= SearchServer.MAX_OFFSET;
        if (previous || next) {
            String link = "/?q=" + URLEncoder.encode(answer.query(), UTF_8)
                    + (size == SearchServer.DEFAULT_LIMIT ? "" : "&amp;limit=" + size) + "&amp;offset=";
            html.append("<nav>");
            html.append(previous ? "<a href=\"" + link + Math.max(0, answer.offset() - size) + "\" rel=\"prev\">Previous</a>"
                    : "<span></span>");
            if (next) html.append("<a href=\"").append(link).append(answer.offset() + size).append("\" rel=\"next\">Next</a>");
            html.append("</nav>\n");
        }
    }

    /** Whether an address is an http or https one, the only kind a result links to. */
    static boolean isWebAddress(String url) {
        return url.regionMatches(true, 0, "http://", 0, 7) || url.regionMatches(true, 0, "https://", 0, 8);
    }

    private static void snippet(StringBuilder html, Snippet snippet) {
        String text = snippet.text();
        int at = 0;
        for (Snippet.Highlight highlight : snippet.highlights()) {
            html.append(escape(text.substring(at, highlight.start()))).append("<mark>")
                    .append(escape(text.substring(highlight.start(), highlight.end()))).append("</mark>");
            at = highlight.end();
        }
        html.append(escape(text.substring(at)));
    }

    /** Text made safe to put in HTML, between tags or in a quoted attribute. */
    static String escape(String text) {
        StringBuilder out = new StringBuilder(text.length() + 16);
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            switch (c) {
                case '&' -> out.append("&amp;");
                case '<' -> out.append("&lt;");
                case '>' -> out.append("&gt;");
                case '"' -> out.append("&quot;");
                case '\'' -> out.append("&#39;");
                default -> out.append(c);
            }
        }
        return out.toString();
    }

    private static String hash(String style) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(style.getBytes(UTF_8));
            return "sha256-" + Base64.getEncoder().encodeToString(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new AssertionError("every JDK has SHA-256", e);
        }
    }
}
