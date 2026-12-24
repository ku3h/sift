package io.github.ku3h.sift.crawl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class HtmlParserTest {
    private static final Url PAGE = Url.parse("https://example.com/start/index.html");

    private static HtmlPage parse(String html) {
        return HtmlParser.parse(html, PAGE);
    }

    private static List<String> links(String html) {
        return parse(html).links().stream().map(Url::toString).toList();
    }

    @Test
    void readsTheTitleAndTheTextAReaderSees() {
        HtmlPage page = parse("""
                <!DOCTYPE html>
                <html><head><title>  The   Title &amp; more </title>
                <style>body { color: red }</style>
                <script>if (a < b) { document.write("<p>not text</p>"); }</script>
                </head>
                <body>
                <h1>Heading</h1>
                <p>First <b>bold</b>paragraph.</p>
                <!-- a comment <p>hidden</p> -->
                <p>Second&nbsp;one &copy; 2026 &mdash; caf&eacute; &#233; &#xE9; &#128512;</p>
                <ul><li>one</li><li>two</li></ul>
                </body></html>
                """);
        assertEquals("The Title & more", page.title());
        assertEquals("Heading\nFirst boldparagraph.\nSecond one © 2026 — café é é 😀\none\ntwo", page.text());
        assertFalse(page.noIndex());
        assertFalse(page.noFollow());
    }

    @Test
    void endsALineAtEveryBlock() {
        assertEquals("a\nb\nc", parse("a<br>b<br/>c").text());
        assertEquals("1\n2\n3\n4", parse("<table><tr><td>1</td><td>2</td></tr><tr><th>3<th>4</table>").text());
        assertEquals("inline words", parse("<span>inline</span> <em>words</em>").text());
    }

    @Test
    void collectsLinksResolvedAgainstTheBase() {
        List<String> links = links("""
                <base href="/docs/">
                <a href="page.html">x</a> <a href='../up.html'>y</a> <a href=unquoted.html>z</a>
                <a href="mailto:a@b.c">m</a> <a href="javascript:void(0)">j</a> <a href="#top">self</a>
                <a href="page.html">again</a> <a href="/x?a=1&amp;b=2">amp</a> <a href="?a=1&copy=2">legacy</a>
                <a rel="nofollow ugc" href="/sponsored">s</a> <area href="/area"> <a>no href</a>
                <A HREF="/UPPER" title="a > b">u</A> <a href="  /spaced\n/link ">sp</a>
                """);
        assertEquals(List.of("https://example.com/docs/page.html", "https://example.com/up.html",
                "https://example.com/docs/unquoted.html", "https://example.com/docs/", "https://example.com/x?a=1&b=2",
                "https://example.com/docs/?a=1&copy=2", "https://example.com/area", "https://example.com/UPPER",
                "https://example.com/spaced/link"), links);
    }

    @Test
    void withoutABaseLinksResolveAgainstThePage() {
        assertEquals(List.of("https://example.com/start/next.html"), links("<a href=next.html>n</a>"));
        assertEquals(List.of("https://example.com/start/next.html"), links("<base target=_blank><a href=next.html>n</a>"));
    }

    @Test
    void readsTheRobotsMetaTag() {
        HtmlPage noIndex = parse("<meta name=\"ROBOTS\" content=\"NOINDEX, follow\">");
        assertTrue(noIndex.noIndex());
        assertFalse(noIndex.noFollow());
        HtmlPage none = parse("<meta name=robots content=none>");
        assertTrue(none.noIndex());
        assertTrue(none.noFollow());
        assertFalse(parse("<meta name=description content=noindex>").noIndex());
    }

    @Test
    void leavesOutWhatIsNeverShown() {
        HtmlPage page = parse("""
                <title>Real</title>
                <template><p>template</p><template>nested</template>still template</template>
                <svg><text>svg text</text><title>svg title</title></svg>
                <select><option>Option</option></select>
                <noscript>Enable JavaScript</noscript><textarea>typed</textarea>
                shown
                """);
        assertEquals("Real", page.title());
        assertEquals("shown", page.text());
        assertEquals("after", parse("<svg><circle r=1><p>after</p>").text(), "an unclosed svg ends at HTML");
    }

    @Test
    void forgivesBrokenMarkup() {
        assertEquals("a < b and c > d", parse("a < b and c > d").text());
        assertEquals("x <3 y", parse("x <3 y").text());
        assertEquals("unclosed\nblock", parse("<p>unclosed <div>block").text());
        assertEquals("after", parse("<SCRIPT>x</ScRiPt >after").text());
        assertEquals("after", parse("<script>document.write('</scripty>')</script>after").text());
        assertEquals("before", parse("<p>before</p><script>var x = '<p>';").text(), "an unclosed script takes the rest");
        HtmlPage typo = parse("<title>Broken<p>Real text</p>");
        assertEquals("", typo.title(), "a title without an end tag is empty");
        assertEquals("Broken\nReal text", typo.text(), "and the text isn't lost");
        assertEquals("text", parse("<!doctype html><?xml version='1.0'?><![CDATA[x]]>text").text());
        assertEquals("", parse("").text());
        assertEquals("", parse("<p class='unterminated>tail").text(), "an unterminated quote takes the rest, as in a browser");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
        "&amp;&lt;&gt;&quot;&apos;     | &<>\"'",
        "&copy2026                     | ©2026",
        "&notit;                       | ¬it;",
        "&ampx                         | &x",
        "&unknown;                     | &unknown;",
        "&#0;&#x110000;&#xD800;        | \uFFFD\uFFFD\uFFFD",
        "&#128;&#x99;                  | €™",
        "&#65&#x42;                    | AB",
        "`&#`                          | `&#`",
        "&#x;                          | &#x;",
        "AT&T                          | AT&T",
        "&alpha;&Omega;&sigmaf;        | αΩς",
    })
    void decodesCharacterReferencesInText(String raw, String expected) {
        assertEquals(expected, HtmlParser.decode(raw, false));
    }

    @Test
    void decodesFewerReferencesInAttributes() {
        assertEquals("?a=1&copy=2&ampx", HtmlParser.decode("?a=1&copy=2&ampx", true));
        assertEquals("?a=1&b=2 ©", HtmlParser.decode("?a=1&amp;b=2 &copy", true));
    }

    @Test
    @Timeout(value = 10, unit = TimeUnit.SECONDS)
    void staysFastOnHostilePages() {
        assertEquals("", parse("<title>".repeat(200_000)).title());
        parse("<a ".repeat(300_000));
        parse("<p x=\"".repeat(300_000));
        parse("&".repeat(500_000) + "&#".repeat(200_000));
        parse("<script>" + "</scrip".repeat(200_000));
    }
}
