# Sift: design

The plan, written before the code (December 2026). Parts get checked off as they land, and anything that changes
on the way gets changed here too.

## What it is

A search engine written from scratch in Java 21. It crawls web pages politely, builds an inverted index on disk,
ranks results with BM25 and answers queries over HTTP. No search libraries or services: no Lucene, no
Elasticsearch, no search API. Sift runs on the JDK alone; JUnit is used only for the tests.

## Goals

- Index a real corpus (hundreds of thousands of pages) and answer a query in milliseconds.
- Rank well, and prove it on a standard test collection with human relevance judgments.
- Never corrupt the index: after a crash it is the last complete version, never a half-written one.
- Every number in the README comes from a run anyone can repeat with one command.

Not goals for now: spreading an index across machines, and neural (embedding) search. The second may come back
as an experiment, scored against BM25 on the same judgments.

## How it fits together

```
crawler ─► pages ─► analyzer ─► index writer ─► segments on disk ─► searcher ─► HTTP API and search page
```

### 1. Analyzer: text to terms

- Splits text into words: runs of letters and digits. Apostrophes inside a word are dropped ("don't" becomes
  "dont") and a trailing "'s" goes ("Kush's" becomes "kush"). Each Chinese character is a word of its own, and
  words over 64 characters (encoded data, mostly) are skipped.
- Folds case and accents ("Café" becomes "cafe") after Unicode compatibility normalization (NFKD), so "ﬁle"
  written with a ligature matches "file". Accents come off Latin letters only; in other scripts marks can be part
  of the spelling.
- Drops a short list of very common words ("the", "of", "and"), but keeps their place in the count, so
  positions still say how far apart the remaining words were.
- Stems with Porter's 1980 algorithm, in the reference version he publishes, so "connect", "connected",
  "connecting" and "connection" all become "connect". Words with digits aren't stemmed. A test checks every word
  of Porter's 23,531-word test vocabulary against his reference output.
- Keeps each word's position (for phrase queries) and where it sat in the original text (for highlighting).

The same analyzer reads documents and queries, so both sides agree on what a term is.

### 2. Index

Documents arrive in a buffer in memory: for each term, a postings list of the documents that contain it, how
often, and at which positions. When the buffer is full it is written out as a segment, a set of files that never
change once written:

- **Term dictionary.** Sorted terms in blocks of 64, each block storing only what differs from the term before
  it (front coding). The first term of every block stays in memory, so finding a term is a binary search plus a
  scan of one block.
- **Postings.** Document numbers stored as gaps from the previous one, as variable-length integers (a small gap
  takes one byte), with skip entries every 128 documents so an AND query can jump ahead instead of reading
  everything.
- **Positions** in their own file, read only for phrase queries.
- **Document lengths** (for BM25) and **stored fields** (URL, title, and text for snippets).

Segments are read through memory maps (`FileChannel.map`), so the operating system's page cache does the caching.

- **Merging.** Small segments are merged into bigger ones in the background, a few of similar size at a time, so
  a search only has to visit a handful of segments.
- **Deletes.** A deleted document is marked in its segment's bitset and dropped at the next merge.
- **Commits.** New segment files are written and flushed to disk (`fsync`), then a new commit file listing the live
  segments is written and renamed over the old one in a single step. A crash at any moment leaves the previous
  commit readable. A test kills the process mid-write, many times, and checks every acknowledged document is still
  there (the same idea as the crash test in my key-value engine).

### 3. Search

- **Queries.** Every word is required, as in a web search engine. `OR` in capitals accepts either of two words
  and binds tighter than the words around it, so `java OR kotlin tutorial` needs a tutorial in either language.
  A minus leaves a word or phrase out, quotes find an exact phrase, and `title:` or `body:` looks in one field. A
  word the analyzer splits, like "state-of-the-art", is searched as a phrase, and nothing typed is ever an error.
  The ranking experiments use a second mode where any of the words may match, since requiring every word of a
  sentence-long question would match almost nothing.
- **Phrases** match on word positions within one field. Stopwords keep their place, so "university of
  pennsylvania" also matches "university in pennsylvania".
- **Ranking.** BM25F: a term's count in each field is weighted (a title match counts double for now) and adjusted
  for the field's length against its average, then the fields are added up before repeats even out. The average
  counts only pages that have the field, so pages without a title don't make every real title look long. k1 = 1.2
  and b = 0.75 to start, until the Cranfield runs say otherwise. A phrase scores like a term that occurs as often
  as the phrase does, with its terms' rareness added up. Equal scores go to the lower document number, so results
  never shuffle between runs. Later, a PageRank score from the crawl's link graph as a small boost.
- **Top results without scoring everything.** Documents are visited in order across all of a query's terms (WAND):
  a document whose best possible score can't reach the current top 10 is skipped without being scored. A test
  checks it returns exactly what scoring every document would, and the benchmark reports how many documents it
  skipped.
- **Snippets.** The stretch of text with the most query words, with those words highlighted.

### 4. Crawler

- **Virtual threads** (Java 21): thousands of downloads in flight without a thread pool to size.
- **Polite.** Reads and obeys `robots.txt` (RFC 9309), sends one request at a time to each host with a pause in
  between, says who it is in its User-Agent, and stays inside the sites it was given.
- **Duplicates.** URLs are normalized before they're compared, and pages whose text is a near copy of one already
  seen (SimHash) are skipped.
- **HTML.** A small hand-written reader takes the title, the visible text and the links, and skips scripts and
  styles.
- Fetched pages are saved, so the index can be rebuilt without crawling again.

### 5. Server

- The JDK's built-in HTTP server on virtual threads. `GET /search?q=…` returns JSON (results, snippets, timings),
  and `/` serves a small search page.
- Many searches run at once. Each sees a fixed set of segments, and a new commit is picked up without a restart.

## Measuring it

- **Ranking quality.** The Cranfield collection: 1,400 abstracts of aerodynamics papers, 225 queries, and
  relevance judgments made by people. Reported as MAP, nDCG@10 and precision at 10, for TF-IDF, BM25, and BM25
  with and without stemming and stopwords, so each part's effect shows.
- **Speed and size.** A large corpus (Simple English Wikipedia, about a quarter of a million articles): documents
  indexed per second, index size against the raw text, and query time at the median, 95th and 99th percentile,
  with and without WAND.

Test collections and corpora are downloaded by a script and never committed. The only test data in the repo is
Porter's stemmer vocabulary (350 KB).

## Order of work

- [x] Plan and Maven build.
- [x] Analyzer: words, folding, stopwords, Porter stemmer.
- [x] Index in memory, BM25F, boolean and phrase queries, query parser.
- [ ] Segments on disk: compression, memory maps, commits, merging, the crash test.
- [ ] Crawler.
- [ ] Server and search page, snippets, WAND.
- [ ] Evaluation and benchmarks, then a README with real numbers.
