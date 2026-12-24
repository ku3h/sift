/**
 * The crawler: it fetches pages politely, reads them, and hands them to an index writer.
 *
 * <p>{@link io.github.ku3h.sift.crawl.Url} puts addresses in one canonical form, so each page is fetched once
 * however it's linked, and {@link io.github.ku3h.sift.crawl.HtmlParser} reads a page's title, text and links.
 */
package io.github.ku3h.sift.crawl;
