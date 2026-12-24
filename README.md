# Sift

[![CI](https://github.com/ku3h/sift/actions/workflows/ci.yml/badge.svg)](https://github.com/ku3h/sift/actions/workflows/ci.yml)

Finds the pages that answer your question, best first. Sift is a search engine written from scratch in Java 21: a
polite crawler, an inverted index on disk, BM25 ranking and a small search server. It runs on the JDK alone, with no
search libraries or services underneath.

**Status:** being built one part at a time (December 2026). Done so far: the analyzer, which turns text into
search terms; search, ranked with BM25F; and the index on disk. Queries can require words, accept either of two
with `OR`, leave words out with a minus, match `"exact phrases"` and look in titles only. The index is made of
segments that never change once written, with compressed postings and skip lists. Pages can be deleted or replaced
by URL, segments merge in the background, and commits are atomic: a test kills the writer at random moments, again
and again, and checks that every acknowledged page survives and nothing half written does. The stemmer gives the
same stem as Porter's reference version for all 23,531 words of his test vocabulary, and the ranking tests check
scores against numbers worked out by hand. Next up: the crawler. The plan is in [docs/DESIGN.md](docs/DESIGN.md),
and this README gets real numbers as each part lands.

## Build

Needs JDK 21 or newer. The Maven wrapper fetches the right Maven the first time.

```
./mvnw verify
```

## License

[MIT](LICENSE)
