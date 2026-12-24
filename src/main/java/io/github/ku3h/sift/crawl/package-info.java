/**
 * The crawler: it fetches pages politely, reads them, and hands them to an index writer.
 *
 * <p>{@link io.github.ku3h.sift.crawl.Crawler} runs a crawl and puts the other parts together.
 * {@link io.github.ku3h.sift.crawl.Url} puts addresses in one canonical form, so each page is fetched once however
 * it's linked, and {@link io.github.ku3h.sift.crawl.HtmlParser} reads a page's title, text and links.
 * {@link io.github.ku3h.sift.crawl.RobotsTxt} says what a site allows, {@link io.github.ku3h.sift.crawl.SimHash}
 * spots pages that are near copies of others, and every response is saved in a WARC file
 * ({@link io.github.ku3h.sift.crawl.WarcWriter}), so the index can be rebuilt without fetching anything again.
 */
package io.github.ku3h.sift.crawl;
