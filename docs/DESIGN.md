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
- **Top results without scoring everything (WAND, Broder and others, 2003).** Each term knows the most it can add
  to a score: BM25's count part only approaches k1 + 1, so a term never adds more than its rareness times k1 + 1
  (plus a hair, so rounding can't undercut it). The search keeps one cursor per term, sorted by the document each
  is on, and adds up their bounds in that order until the total beats the current tenth-best score. The document
  where that happens is the first that could make the top ten, so everything before it is skipped unscored. The
  first 1,000 matches are always scored, so the count is exact up to 1,000 and "at least" past it, as in Lucene.
  WAND runs when the query as a whole is an OR, as in the any-word mode; a query that requires every word only
  visits pages that have all of them anyway. Its tests run 152 queries over 4,000 made-up pages with words drawn
  the way real text draws them (Zipf's law), in memory and on disk with deleted pages, and check the results are
  exactly what scoring every page gives (same pages, same order, same scores) while scoring under half as many.
  The benchmark will report how much it skips on real text.
- **Snippets.** Up to 30 words: the stretch with the most different query words, then the most matches, centred
  and cut to 300 characters at most without cutting a match, with "…" where text was left out. The words are
  matched with the index's own analyzer, so a search for "apple" marks "Apples", and words after a minus aren't
  marked. Only the first 100,000 characters of a page are looked at, so a huge page can't slow a search down.

### 4. Crawler

The crawler starts from a few addresses and follows links, staying on their hosts (with or without `www.`) and
ports, up to a thousand pages and ten links deep unless told otherwise. Each fetch runs on its own virtual thread (Java 21), so
many sites can be crawled at once without a thread pool to size, and a scheduler hands out requests as sites
become free.

- **Polite.** Before anything else on a site (a scheme, host and port), it reads `robots.txt` and obeys it, as
  RFC 9309 says: the rules for `siftbot`, or else the ones for `*`; the longest matching rule wins, and `Allow`
  wins a tie; `*` and `$` work in patterns; up to five redirects are followed. A missing `robots.txt` (a 4xx)
  means no rules, and one that can't be read (a 5xx, a 429, no answer) means stay away. Each site gets one request
  at a time with a pause in between: a second, or the site's `Crawl-delay` if that's longer, up to five minutes. A
  429 or 503 makes it back off for as long as `Retry-After` asks, between a second and two minutes, and try the
  page again, twice at most. Its User-Agent says who it is and links here.
- **Fetching.** The JDK's `HttpClient`, with redirects left to the crawler, so each new address is checked
  against `robots.txt` and the crawl's scope like any other link. Every fetch has a deadline for the whole
  exchange, body included, so a server that sends a byte a minute can't hold it up, and a size limit (5 MiB): a
  longer page is cut there and marked as cut. Gzip is accepted, and decompressing stops at 16 MB, so a small zip
  bomb can't fill the memory. The character set is found the way browsers find it: a byte order mark, then the
  `Content-Type` header, then a `<meta charset>` in the first 1,024 bytes, then UTF-8, with Latin-1 labels read as
  windows-1252.
- **Addresses.** Parsed and resolved as RFC 3986 says (all the examples in its section 5.4 are tests), then put in
  one form: lower-case scheme and host, international domain names in ASCII, no default port, no `.` or `..`
  segments, percent escapes made consistent, no fragment, and no tracking parameters (`utm_*`, `fbclid`, `gclid`,
  `msclkid`). A page linked ten different ways is fetched once.
- **HTML.** A forgiving reader, written by hand, takes the title, the visible text and the links. It skips
  scripts, styles, templates, SVG and the other parts a reader never sees, decodes character references (keeping
  the windows-1252 quirks browsers keep), follows `<base href>`, and respects `rel=nofollow` and
  `<meta name=robots>`. A test feeds it pages built to be slow, such as 200,000 `<title>` tags that never close,
  and it has to get through them in seconds.
- **Near-duplicates.** Each page's text gets a 64-bit SimHash (Charikar, 2002) of its three-word shingles. Pages
  within 3 bits of each other count as copies, the threshold a Google study of 8 billion web pages settled on
  (Manku, Jain and Das Sarma, 2007), and only the first is indexed. To find a match without comparing every pair,
  fingerprints are filed under each of their four 16-bit blocks: two fingerprints within 3 bits must agree exactly
  on at least one block. In the tests, a one-word edit to a long page stays within 3 bits at least 90 times in
  100, and unrelated pages are always more than 12 bits apart.
- **Saved pages.** Every response goes into a WARC file (ISO 28500, the format of web archives), each record
  compressed on its own, so a crash can damage only the record being written, and the reader stops cleanly there.
  The WARC file is forced to disk before each index commit, so the index never holds a page the archive could
  lose. `sift reindex` builds an index from WARC files without fetching anything, and a test checks it ends up
  with exactly the pages the crawl indexed.
- **Stopping.** Ctrl+C stops a crawl: requests already out finish, and their pages are indexed and committed. If
  the index or the WARC file fails, the crawl stops at once, since nothing more could be saved.

The tests crawl small sites served on the test machine by the JDK's own HTTP server; none of them touch the real
web. The server notes when each request arrives and when it starts answering, so "one request at a time, with a
pause" is measured, not assumed. Breaking the crawler on purpose (ignoring `robots.txt`, dropping the pause,
letting two requests to one site overlap, or turning off the near-duplicate check) makes them fail.

### 5. Server

- **Answers.** The JDK's built-in HTTP server, with a virtual thread per request. `GET /search?q=…` answers in
  JSON: how many pages match and whether that count is exact, how long the search and the snippets took, and each
  result's address, title, score and snippet, with the marked words as character ranges. `offset` and `limit` page
  through the results. `GET /` is a search page built on the server, so it works without JavaScript.
- **Safe to show.** Everything that comes from a page or a query is escaped, results only link to http and https
  addresses, and the page's Content-Security-Policy lets nothing load but its own style sheet, named by its hash.
  A bad request gets a 400 that says what's wrong: a query over 500 characters, a page size outside 1 to 50, an
  offset past 1,000. Anything but GET and HEAD gets a 405.
- **A new commit without a restart.** Each search reads one commit from start to finish. At most once a second,
  before a search, the server checks for a newer commit and opens it; the old one closes once its last search
  is done. A running search is never interrupted, because when a thread reading a file is interrupted, Java
  closes the file for every thread reading it.
- **Tests.** JSON and the page (including a page whose title is a script tag), paging, errors, a new commit picked
  up between two searches, and 320 searches from 8 clients while a writer commits 25 times and merges, after
  which every replaced commit has been closed.

### 6. Hostile input

Everything Sift reads from outside can be wrong on purpose or by accident: a page built to confuse parsers, a
link to every port on a machine, a query full of broken escapes, a disk that flips a bit. Fuzz tests feed each
reader random and hostile input and check what must always hold, not one expected answer:

- **Addresses** never throw, and an accepted one is ASCII, http or https, the same when read again, and read the
  same way by Java's `URI`, host included.
- **HTML, `robots.txt` and responses** (random content types, character sets, cut-off gzip) fail only as I/O
  errors, never make half a character, give only web links, and a robots file's crawl delay is never negative.
- **WARC files** with bytes changed, cut out, repeated or cut off fail only as I/O errors.
- **Queries** never fail, and WAND gives exactly what scoring every page gives, for any query.
- **Snippets** stay within 300 characters, never cut a character in half, and keep their marks inside the text.
- **The server**, sent random addresses (broken UTF-8, `%00`, script tags, odd request lines), answers 200, 400 or
  404, never 500. Its JSON always parses, and every tag on its page is one the page itself writes, with no event
  handlers and links only to itself or to web addresses.
- **A damaged index**: a few bytes of a segment are changed, then it's opened and searched. Only the commit file
  is checked in full on every open, so the damage reaches the code that decodes it, which has to report it, not
  crash, hang or allocate a huge array.

Each test uses a fixed seed, so a failure happens again on every run. A normal build tries 2,000 inputs a test (500
for the server and the damaged index, which are slower), and `-Dsift.fuzz=40000` makes the hunt twenty times
longer; every suite passes that too. Between them, the fuzz tests, a few attacks written by hand, and reading the
code around what they caught found seven bugs. Each is fixed and has its own test now:

- A crawler that followed a link to any port of a seed's host. Each port is a different server with its own
  `robots.txt`, so a page could make it scan the machine's ports. It now stays on the seeds' ports.
- A page with 5,000 links queued all of them, though the crawl could fetch only three more pages. It now queues
  no more addresses than it can still fetch.
- A snippet of 10,004 characters, from a word wrapped in 5,000 brackets and 5,000 dots, and others past 300 from
  long words. Snippets now keep three marks of punctuation at each end and cut inside a word if they must, but
  never between the two halves of an emoji.
- Letters sent without escaping (curl sends `café` as raw UTF-8) read as `cafÃ©`, since the JDK's server reads
  each byte as a character. They're now read as UTF-8. `limit` and `offset` also took `+5` and digits from other
  scripts, because `Integer.parseInt` does; now they take plain digits only.
- A changed byte in a postings file gave document 6,888 in a segment of 300, and the search crashed. Document
  numbers now have to increase and stay inside the segment, a frequency can't claim more positions than the file
  has bytes left, and positions have to increase.
- A block of stored pages could claim to inflate to 2 GB, and Sift would make the array before finding out it
  can't. Deflate can't expand data more than 1,032 times, so anything past that is now refused.
- `sift search` on a damaged index printed a stack trace. It now says `sift: the index is damaged:` and what's
  wrong, in one line.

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
- [x] Crawler: robots.txt, one request at a time per site, near-duplicates, WARC files, and a command line.
- [x] Server and search page, snippets, WAND.
- [x] Fuzz tests for everything that reads outside input, and fixes for what they found.
- [ ] Evaluation and benchmarks, then a README with real numbers.
