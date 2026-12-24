package io.github.ku3h.sift.server;

import java.util.Locale;

/** Just enough JSON writing for the server's answers: Sift uses no libraries. */
final class Json {
    private final StringBuilder out = new StringBuilder();
    private boolean comma; // a value came before, at this level

    Json open() {
        separate();
        out.append('{');
        comma = false;
        return this;
    }

    Json close() {
        out.append('}');
        comma = true;
        return this;
    }

    Json openList() {
        separate();
        out.append('[');
        comma = false;
        return this;
    }

    Json closeList() {
        out.append(']');
        comma = true;
        return this;
    }

    /** A name in an object; the value written next goes with it. */
    Json name(String name) {
        separate();
        quote(name);
        out.append(':');
        comma = false;
        return this;
    }

    Json value(String value) {
        separate();
        quote(value);
        comma = true;
        return this;
    }

    Json value(long value) {
        separate();
        out.append(value);
        comma = true;
        return this;
    }

    Json value(boolean value) {
        separate();
        out.append(value);
        comma = true;
        return this;
    }

    /** A number, as many digits as {@code double} holds. JSON has no NaN or infinity, so those are refused. */
    Json value(double value) {
        if (!Double.isFinite(value)) throw new IllegalArgumentException("JSON has no " + value);
        separate();
        out.append(value);
        comma = true;
        return this;
    }

    /** A number with {@code digits} decimals, for timings. */
    Json value(double value, int digits) {
        if (!Double.isFinite(value)) throw new IllegalArgumentException("JSON has no " + value);
        separate();
        out.append(String.format(Locale.ROOT, "%." + digits + "f", value));
        comma = true;
        return this;
    }

    private void separate() {
        if (comma) out.append(',');
    }

    private void quote(String text) {
        out.append('"');
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> {
                    boolean lone = Character.isHighSurrogate(c) ? i + 1 == text.length() || !Character.isLowSurrogate(text.charAt(i + 1))
                            : Character.isLowSurrogate(c) && (i == 0 || !Character.isHighSurrogate(text.charAt(i - 1)));
                    if (lone) out.append('\uFFFD'); // half a character, which no encoding can carry
                    else if (c < 0x20) out.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
                    else out.append(c);
                }
            }
        }
        out.append('"');
    }

    @Override
    public String toString() {
        return out.toString();
    }
}
