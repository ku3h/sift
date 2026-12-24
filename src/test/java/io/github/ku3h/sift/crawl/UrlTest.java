package io.github.ku3h.sift.crawl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.Test;

class UrlTest {
    private static final Url RFC_BASE = Url.parse("http://a/b/c/d;p?q");

    /** RFC 3986, section 5.4: every example, normal and abnormal. Fragments are dropped, and "/" ends a bare host. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', emptyValue = "", value = {
        "g            | http://a/b/c/g",
        "./g          | http://a/b/c/g",
        "g/           | http://a/b/c/g/",
        "/g           | http://a/g",
        "//g          | http://g/",
        "?y           | http://a/b/c/d;p?y",
        "g?y          | http://a/b/c/g?y",
        "#s           | http://a/b/c/d;p?q",
        "g#s          | http://a/b/c/g",
        "g?y#s        | http://a/b/c/g?y",
        ";x           | http://a/b/c/;x",
        "g;x          | http://a/b/c/g;x",
        "g;x?y#s      | http://a/b/c/g;x?y",
        "''           | http://a/b/c/d;p?q",
        ".            | http://a/b/c/",
        "./           | http://a/b/c/",
        "..           | http://a/b/",
        "../          | http://a/b/",
        "../g         | http://a/b/g",
        "../..        | http://a/",
        "../../       | http://a/",
        "../../g      | http://a/g",
        "../../../g   | http://a/g",
        "../../../../g | http://a/g",
        "/./g         | http://a/g",
        "/../g        | http://a/g",
        "g.           | http://a/b/c/g.",
        ".g           | http://a/b/c/.g",
        "g..          | http://a/b/c/g..",
        "..g          | http://a/b/c/..g",
        "./../g       | http://a/b/g",
        "./g/.        | http://a/b/c/g/",
        "g/./h        | http://a/b/c/g/h",
        "g/../h       | http://a/b/c/h",
        "g;x=1/./y    | http://a/b/c/g;x=1/y",
        "g;x=1/../y   | http://a/b/c/y",
        "g?y/./x      | http://a/b/c/g?y/./x",
        "g?y/../x     | http://a/b/c/g?y/../x",
        "g#s/./x      | http://a/b/c/g",
        "g#s/../x     | http://a/b/c/g",
        "http:g       | http://a/b/c/g",
    })
    void resolvesEveryRfcExample(String reference, String expected) {
        assertEquals(expected, RFC_BASE.resolve(reference).toString());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "HTTP://Example.COM:80/a/%7euser/%2f/%e2%82%ac?q=%41%3d#top | http://example.com/a/~user/%2F/%E2%82%AC?q=A%3D",
        "https://example.com:443                                    | https://example.com/",
        "https://example.com:8443/x                                 | https://example.com:8443/x",
        "http://user:secret@example.com/                            | http://example.com/",
        "http://example.com/a b/ü?x=ä ö                             | http://example.com/a%20b/%C3%BC?x=%C3%A4%20%C3%B6",
        "http://example.com/100%                                    | http://example.com/100%25",
        "http://example.com/%2e%2E/x/%2E/y                          | http://example.com/x/y",
        "http://example.com/?utm_source=x&id=3&fbclid=a&UTM_Medium=y | http://example.com/?id=3",
        "http://example.com/?utm_source=x                           | http://example.com/",
        "http://example.com/?a=1&&b=2&                              | http://example.com/?a=1&b=2",
        "http://bücher.example/                                     | http://xn--bcher-kva.example/",
        "http://example.com./                                       | http://example.com/",
        "http://[2001:DB8::1]:8080/                                 | http://[2001:db8::1]:8080/",
        "http://example.com/a[1]?b[]=1                              | http://example.com/a%5B1%5D?b%5B%5D=1",
    })
    void normalizes(String text, String expected) {
        assertEquals(expected, Url.parse(text).toString());
    }

    @Test
    void forgivesWhatBrowsersForgive() {
        assertEquals("http://example.com/a/b", Url.parse("  http://example.com/a\n/b\t ").toString());
        assertEquals("http://example.com/a/b?c%5Cd", Url.parse("http:\\\\example.com\\a\\b?c\\d").toString());
        assertEquals("http://example.com/a", Url.parse("http:example.com/a").toString());
        assertEquals("http://example.com/", Url.parse("http:///example.com").toString());
        Url page = Url.parse("https://example.com/dir/page.html");
        assertEquals("https://example.com/dir/my%20page:2.html", page.resolve("my page:2.html").toString());
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "mailto:someone@example.com", "javascript:void(0)", "ftp://example.com/", "data:text/html,hi", "/relative",
        "example.com/page", "http://", "http:", "http:///", "http://exa mple.com/", "http://example.com:99999/",
        "http://example.com:0/", "http://example.com:abc/", "http://[::1/", "http://[zz::1]/", "http://a..b/", "",
    })
    void refusesWhatIsNotAWebAddress(String text) {
        assertNull(Url.tryParse(text), text);
        assertThrows(IllegalArgumentException.class, () -> Url.parse(text));
    }

    @Test
    void refusesVeryLongAddresses() {
        String path = "/a".repeat(Url.MAX_LENGTH / 2);
        assertNull(Url.tryParse("http://example.com" + path));
        assertEquals(Url.MAX_LENGTH, Url.parse("http://e.com" + "/a".repeat((Url.MAX_LENGTH - 12) / 2)).toString().length());
    }

    @Test
    void resolvesLinksFromAPage() {
        Url page = Url.parse("https://example.com/dir/page.html?x=1");
        assertEquals("https://cdn.example.com/x", page.resolve("//cdn.example.com/x").toString());
        assertEquals("https://example.com/dir/other.html", page.resolve("other.html").toString());
        assertEquals("http://elsewhere.org/", page.resolve("HTTP://ELSEWHERE.ORG").toString());
        assertNull(page.tryResolve("mailto:someone@example.com"));
        assertNull(page.tryResolve("javascript:alert(1)"));
        assertEquals("https://example.com/dir/same-scheme", page.resolve("https:same-scheme").toString());
        assertEquals("http://elsewhere.org/x", page.resolve("http:elsewhere.org/x").toString());
    }

    @Test
    void reportsItsParts() {
        Url url = Url.parse("http://Example.com:8080/a/b?c=d#e");
        assertEquals("http", url.scheme());
        assertEquals("example.com", url.host());
        assertEquals(8080, url.port());
        assertEquals("http://example.com:8080", url.origin());
        assertEquals("/a/b?c=d", url.pathAndQuery());
        Url secure = Url.parse("https://example.com");
        assertEquals(443, secure.port());
        assertEquals("https://example.com", secure.origin());
        assertEquals("/", secure.pathAndQuery());
        assertEquals(Url.parse("http://EXAMPLE.com:80"), Url.parse("http://example.com/"));
        assertEquals(Url.parse("http://EXAMPLE.com:80").hashCode(), Url.parse("http://example.com/").hashCode());
    }
}
