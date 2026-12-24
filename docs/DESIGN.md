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
often, and at which positions. When the buffer holds about two million terms it is written out as a segment, six
files that never change once written:

- **Term dictionary.** Sorted terms in blocks of 64, each term storing only what differs from the one before it
  (front coding). The first term of every block stays in memory, so finding a term is a binary search plus one
  read and a scan of one block.
- **Postings.** Document numbers stored as gaps from the previous one, as variable-length integers. The gap is
  shifted left a bit, with the low bit set when the term occurs once in the document, as it does in most, so a
  nearby document costs one byte. Every 128 documents a fixed-size skip entry says where the next block starts;
  an AND query gallops through them and jumps, instead of reading everything before its target.
- **Positions** in their own file, read only when a phrase query asks for them.
- **Document lengths** for BM25, read into memory when a segment opens, and **stored pages** (URL, title, text),
  compressed with DEFLATE in 32 KB blocks.
- **URLs**: a sorted table from each URL to its documents, so a page can be deleted or replaced by its address.

Every file starts with a header (what it is, the format version, and the segment's random id, so a file can't be
mistaken for another segment's) and ends with a CRC-32C checksum. Opening a segment checks the headers and
footers; a merge, and `verify()`, check every byte.

Segments are read with positional reads (`FileChannel.read` at an offset) through a small buffer per reader, and
the operating system's page cache does the caching. The plan was memory maps, but Java 21 can't unmap a file on
demand, and Windows won't delete a file that's still mapped, so merged-away segments would stay on disk until the
garbage collector ran. Memory maps can come back if Sift moves to Java 22, whose `Arena` unmaps on demand.

- **Commits.** New segment files are written and forced to disk (`fsync`), then a new commit file listing the
  segments is written to `COMMIT.tmp`, forced to disk, and renamed over `COMMIT` in a single step. A crash at any
  moment leaves the previous commit readable, and the next writer deletes whatever the crashed one left half done.
  A lock file keeps out a second writer.
- **Deletes.** A page is deleted or replaced by URL. Its bit is set in its segment, and at the next commit the
  segment gets a new deletes file, one generation newer, so readers of the old commit keep the deletes they had.
  Statistics such as the average page length still count deleted pages until a merge drops them, as Lucene's do.
- **Merging.** After each flush the writer looks for segments to merge, as Lucene's LogMergePolicy does: from the
  oldest, take the biggest segment left and every segment within three quarters of its size level, and merge
  neighbouring runs of ten. Only neighbours merge, so pages keep the order they were added in. One merge runs at a
  time, on its own thread, and pages deleted while it runs are carried over to the new segment.
- **The crash test** starts a writer in a separate process and kills it at a random moment, again and again,
  while it adds, replaces and deletes pages, flushes, merges and commits. After every kill the index has to open,
  pass its checksums, and hold exactly what one commit held, at or after the last commit the writer reported:
  nothing acknowledged lost, nothing half done, no page twice. It's the same idea as the crash test in my
  key-value engine. CI kills the writer 20 times on every push, and `-Dsift.crashRuns=500` runs it longer. Killing
  a process can't lose what it already handed to the operating system, so this tests the commit protocol and
  recovery; surviving a power cut rests on fsync.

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
- [x] Segments on disk: compression, commits, deletes, merging, the crash test.
- [ ] Crawler.
- [ ] Server and search page, snippets, WAND.
- [ ] Evaluation and benchmarks, then a README with real numbers.
