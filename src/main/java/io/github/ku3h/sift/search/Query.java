package io.github.ku3h.sift.search;

import io.github.ku3h.sift.index.Field;
import java.util.List;

/** A search, made of analyzed terms. A field of null means the title or the body. */
public sealed interface Query {
    /** Documents that hold the term. */
    record Term(Field field, String term) implements Query {
    }

    /** Documents that match any of the parts. The more parts a document matches, the higher it scores. */
    record Any(List<Query> parts) implements Query {
        public Any {
            parts = List.copyOf(parts);
        }
    }

    /**
     * Documents that match every part of {@code must} and none of {@code mustNot}. Only the {@code must} parts add
     * to the score, and with no {@code must} parts nothing matches.
     */
    record All(List<Query> must, List<Query> mustNot) implements Query {
        public All {
            must = List.copyOf(must);
            mustNot = List.copyOf(mustNot);
        }
    }
}
