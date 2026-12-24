# Porter's test vocabulary

`voc.txt` is a list of 23,531 English words, and `output.txt` has the stem that Martin Porter's reference version
of his stemmer gives for each one, line by line. Both come unchanged from his page for the algorithm,
https://tartarus.org/martin/PorterStemmer/, where he offers them for testing implementations.
`PorterStemmerTest` checks Sift's stemmer against every line.
