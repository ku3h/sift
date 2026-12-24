# Sift

[![CI](https://github.com/ku3h/sift/actions/workflows/ci.yml/badge.svg)](https://github.com/ku3h/sift/actions/workflows/ci.yml)

Finds the pages that answer your question, best first. Sift is a search engine written from scratch in Java 21: a
polite crawler, an inverted index on disk, BM25 ranking and a small search server. It runs on the JDK alone, with no
search libraries or services underneath.

**Status:** just started (December 2026). The plan is in [docs/DESIGN.md](docs/DESIGN.md), and this README gets
real numbers as each part lands.

## Build

Needs JDK 21 or newer. The Maven wrapper fetches the right Maven the first time.

```
./mvnw verify
```

## License

[MIT](LICENSE)
