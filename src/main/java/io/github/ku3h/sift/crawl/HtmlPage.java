package io.github.ku3h.sift.crawl;

import java.util.List;

/**
 * What a crawler needs from a web page.
 *
 * @param title    the page's title, or empty if it has none
 * @param text     the text a reader sees, one line per paragraph, heading, list item and so on
 * @param links    the pages it links to, resolved and normalized, each once, in the order they first appear
 * @param noIndex  the page asks search engines not to index it ({@code <meta name="robots" content="noindex">})
 * @param noFollow the page asks search engines not to follow its links
 */
public record HtmlPage(String title, String text, List<Url> links, boolean noIndex, boolean noFollow) {
    public HtmlPage {
        links = List.copyOf(links);
    }
}
