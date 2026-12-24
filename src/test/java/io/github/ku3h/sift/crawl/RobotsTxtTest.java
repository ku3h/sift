package io.github.ku3h.sift.crawl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class RobotsTxtTest {
    /** The example in RFC 9309, section 5.1. */
    private static final String RFC_EXAMPLE = """
            User-Agent: *
            Disallow: *.gif$
            Disallow: /example/
            Allow: /publications/

            User-Agent: foobot
            Disallow:/
            Allow:/example/page.html
            Allow:/example/allowed.gif

            User-Agent: barbot
            User-Agent: bazbot
            Disallow: /example/page.html

            User-Agent: quxbot

            EOF
            """;

    @ParameterizedTest
    @CsvSource({
        "foobot, /example/page.html, true",
        "foobot, /example/allowed.gif, true",
        "foobot, /example/other.html, false",
        "foobot, /, false",
        "FooBot, /, false",
        "barbot, /example/page.html, false",
        "bazbot, /example/page.html, false",
        "barbot, /example/other.html, true",
        "barbot, /pictures/a.gif, true",
        "quxbot, /example/page.html, true",
        "siftbot, /example/page.html, false",
        "siftbot, /publications/paper.html, true",
        "siftbot, /pictures/a.gif, false",
        "siftbot, /pictures/a.gif?size=big, true",
        "siftbot, /, true",
    })
    void followsTheRfcExample(String agent, String path, boolean allowed) {
        assertEquals(allowed, RobotsTxt.parse(RFC_EXAMPLE, agent).allows(path), agent + " " + path);
    }

    private static boolean allows(String robots, String path) {
        return RobotsTxt.parse(robots, "siftbot").allows(path);
    }

    @Test
    void theLongestMatchDecides() {
        String rules = "user-agent: siftbot\nallow: /p\ndisallow: /\n";
        assertTrue(allows(rules, "/page"));
        assertFalse(allows(rules, "/"));
        assertFalse(allows(rules, "/other"));
        assertTrue(allows("user-agent: siftbot\nallow: /folder\ndisallow: /folder\n", "/folder/page"), "allow wins a tie");
        assertFalse(allows("user-agent: siftbot\nallow: /page\ndisallow: /*.htm\n", "/page.htm"));
        String root = "user-agent: siftbot\nallow: /$\ndisallow: /\n";
        assertTrue(allows(root, "/"));
        assertFalse(allows(root, "/page.htm"));
    }

    @Test
    void wildcardsMatchAnyRunAndDollarAnchorsTheEnd() {
        String rules = "user-agent: *\ndisallow: /*.php$\ndisallow: /fish*\ndisallow: /*?\ndisallow: /a*b*c\n";
        assertFalse(allows(rules, "/x.php"));
        assertFalse(allows(rules, "/folder/x.php"));
        assertTrue(allows(rules, "/x.php5"));
        assertFalse(allows(rules, "/fish.html"));
        assertFalse(allows(rules, "/fishheads/catfish.php?x=1"));
        assertTrue(allows(rules, "/Fish.asp"), "matching is case-sensitive");
        assertFalse(allows(rules, "/page?query"));
        assertFalse(allows(rules, "/a1b2c3"));
        assertTrue(allows(rules, "/a1c2b3"));
        assertFalse(allows("user-agent: *\ndisallow: *\n", "/anything"));
        assertTrue(allows("user-agent: *\ndisallow: /x$\n", "/x/"));
    }

    @Test
    void mergesEveryGroupThatNamesTheCrawler() {
        String rules = """
                user-agent: siftbot
                disallow: /a

                user-agent: other
                disallow: /b

                user-agent: SiftBot/2.1
                disallow: /c
                """;
        assertFalse(allows(rules, "/a"));
        assertTrue(allows(rules, "/b"));
        assertFalse(allows(rules, "/c"));
        assertTrue(allows("user-agent: siftbot-news\ndisallow: /\n", "/x"), "a longer token is another crawler");
        assertFalse(allows("user-agent: *\ndisallow: /\nuser-agent: other\nallow: /\n", "/x"));
    }

    @Test
    void readsWhatSitesActuallyWrite() {
        String messy = "\uFEFFUser-Agent : * # everyone\r\n\r\nDisallow : /private # keep out\rDISALLOW: /tmp\n"
                + "Sitemap: https://example.com/sitemap.xml\nfoo bar\nDisallow:\n";
        assertFalse(allows(messy, "/private/x"));
        assertFalse(allows(messy, "/tmp"));
        assertTrue(allows(messy, "/public"));
        assertTrue(allows("disallow: /\nuser-agent: *\nallow: /x\n", "/y"), "rules before any user-agent count for nobody");
        assertTrue(allows("", "/anything"));
        assertTrue(allows("user-agent: *\ndisallow: /\n", "/robots.txt"), "robots.txt itself is always allowed");
        String sitemapBetween = "user-agent: a\nsitemap: https://example.com/s.xml\nuser-agent: siftbot\ndisallow: /x\n";
        assertFalse(allows(sitemapBetween, "/x"), "a sitemap line doesn't end a group");
        assertFalse(allows("user-agent: *\ndisallow: private\n", "/private"), "a pattern without a slash gets one");
    }

    @Test
    void comparesPercentEncodedForms() {
        assertFalse(allows("user-agent: *\ndisallow: /ä\n", Url.parse("http://e.com/ä").pathAndQuery()));
        assertFalse(allows("user-agent: *\ndisallow: /%7Euser\n", Url.parse("http://e.com/~user/x").pathAndQuery()));
        assertFalse(allows("user-agent: *\ndisallow: /a%2fb\n", Url.parse("http://e.com/a%2Fb").pathAndQuery()));
        assertTrue(allows("user-agent: *\ndisallow: /a%2Fb\n", Url.parse("http://e.com/a/b").pathAndQuery()));
    }

    @Test
    void readsTheCrawlDelay() {
        assertEquals(Optional.of(Duration.ofMillis(2500)),
                RobotsTxt.parse("user-agent: *\ncrawl-delay: 2.5\n", "siftbot").crawlDelay());
        assertEquals(Optional.empty(), RobotsTxt.parse("user-agent: *\ncrawl-delay: soon\n", "siftbot").crawlDelay());
        assertEquals(Optional.empty(), RobotsTxt.parse("user-agent: other\ncrawl-delay: 5\n", "siftbot").crawlDelay());
        assertEquals(Optional.of(Duration.ofSeconds(1)),
                RobotsTxt.parse("user-agent: siftbot\ncrawl-delay: 1\nuser-agent: *\ncrawl-delay: 9\n", "siftbot").crawlDelay());
    }

    @Test
    void decidesFromTheStatusWhenThereIsNothingToRead() {
        assertTrue(RobotsTxt.forStatus(404).allows("/x"));
        assertTrue(RobotsTxt.forStatus(403).allows("/x"));
        assertFalse(RobotsTxt.forStatus(429).allows("/x"));
        assertFalse(RobotsTxt.forStatus(500).allows("/x"));
        assertFalse(RobotsTxt.forStatus(503).allows("/x"));
    }

    @Test
    void ignoresWhatComesAfterTheSizeLimit() {
        String padded = "user-agent: *\n" + "#".repeat(RobotsTxt.MAX_LENGTH) + "\ndisallow: /late\n";
        assertTrue(allows(padded, "/late"));
    }

    @Test
    @Timeout(value = 10, unit = TimeUnit.SECONDS)
    void staysFastOnHostileFiles() {
        String rule = "disallow: /" + "*a".repeat(200) + "*b\n";
        RobotsTxt robots = RobotsTxt.parse("user-agent: *\n" + rule.repeat(1000), "siftbot");
        String path = "/" + "a".repeat(2000);
        for (int i = 0; i < 20; i++) assertTrue(robots.allows(path));
    }
}
