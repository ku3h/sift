package io.github.ku3h.sift.index;

import java.util.Objects;

/** A page as Sift stores it: where it came from, its title and its text. A missing title or body is empty. */
public record Document(String url, String title, String body) {
    public Document {
        Objects.requireNonNull(url, "url");
        title = title == null ? "" : title;
        body = body == null ? "" : body;
    }

    /** The text of one indexed field. */
    public String text(Field field) {
        return switch (field) {
            case TITLE -> title;
            case BODY -> body;
        };
    }
}
