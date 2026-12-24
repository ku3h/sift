# Sift

[![CI](https://github.com/ku3h/sift/actions/workflows/ci.yml/badge.svg)](https://github.com/ku3h/sift/actions/workflows/ci.yml)

Finds the pages that answer your question, best first. Sift is a search engine written from scratch in Java 21: a
polite crawler, an inverted index on disk, BM25 ranking and a small search server. It runs on the JDK alone, with no
search libraries or services underneath.

**Status:** being built one part at a time (December 2026). Done so far:

- **Analyzer.** Turns text into search terms. The stemmer gives the same stem as Porter's reference version for
  all 23,531 words of his test vocabulary.
- **Search.** Ranked with BM25F. Queries can require words, accept either of two with `OR`, leave words out with
  a minus, match `"exact phrases"` and look in titles only. The ranking tests check scores against numbers worked
  out by hand. WAND skips pages that can't make the top ten, and a test checks it returns exactly what scoring
  every page would. Each result comes with a snippet: the stretch of the page with the most of your words, marked.
- **Index on disk.** Segments that never change once written, with compressed postings and skip lists. Pages can
  be deleted or replaced by URL, segments merge in the background, and commits are atomic: a test kills the
  writer at random moments, again and again, and checks that every acknowledged page survives and nothing half
  written does.
- **Crawler.** Reads `robots.txt` and obeys it, sends each site one request at a time with a pause in between,
  skips near-duplicate pages (SimHash), and saves every response in a WARC file, so the index can be rebuilt
  without crawling again. Its tests crawl sites served on the test machine, never the real web.
- **Server.** A search page that works without JavaScript, and JSON at `/search?q=…` with snippets and timings. A
  new commit to the index shows up without a restart, and searches keep running while it lands.
- **Hostile input.** Fuzz tests feed random and hostile input to everything that reads from outside: addresses,
  HTML, `robots.txt`, WARC files, queries, the server, and index files damaged a few bytes at a time. With a few
  attacks written by hand, they found seven bugs, from a 10,004-character snippet to a search that crashed on one
  changed byte. Each is fixed and has its own test; the list is in the
  [design notes](docs/DESIGN.md#6-hostile-input).

Next up: measuring it. Ranking quality on a standard test collection with relevance judgments made by people, and
speed on Simple English Wikipedia. The plan is in [docs/DESIGN.md](docs/DESIGN.md), and the numbers will go here.

## Build

Needs JDK 21 or newer. The Maven wrapper fetches the right Maven the first time.

```
./mvnw verify
```

## Try it

```
./mvnw package
java -jar target/sift.jar crawl pages https://example.com/ --warc pages.warc.gz
java -jar target/sift.jar search pages "your words here"
java -jar target/sift.jar reindex rebuilt pages.warc.gz
java -jar target/sift.jar serve pages
```

`crawl` fetches up to 1,000 pages, ten links deep, waiting a second between requests to the same site, into the
folder `pages`. `reindex` builds an index from saved pages without fetching anything. `serve` answers at
http://127.0.0.1:8080/, from this machine only unless `--host` says otherwise. Run the jar with no command to see
every option.

## License

[MIT](LICENSE)
