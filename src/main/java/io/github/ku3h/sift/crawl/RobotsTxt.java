package io.github.ku3h.sift.crawl;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * A site's robots.txt, as it applies to one crawler, read the way RFC 9309 says.
 *
 * <p>The rules come from every group whose user-agent line names the crawler's product token (case ignored, and
 * anything after the token, such as a version, too), merged into one. If no group names it, they come from the
 * groups for {@code *}, and if there are none of those, everything is allowed. A rule matches a path and query that
 * start with its pattern, where {@code *} stands for any run of characters and a {@code $} at the end means the
 * address must end there. The longest matching rule decides, an allow winning a tie, and an address no rule matches
 * is allowed. {@code /robots.txt} itself is always allowed. Patterns are percent-encoded the way {@link Url} encodes
 * paths, so a rule written with {@code ä} matches an address written with {@code %C3%A4}.
 *
 * <p>{@code Crawl-delay} isn't in the RFC, but many sites use it, so it's read too. Lines the RFC doesn't define,
 * such as {@code Sitemap}, are skipped without ending a group.
 */
public final class RobotsTxt {
    /** The RFC asks crawlers to read at least 500 KiB; anything after this many characters is ignored. */
    public static final int MAX_LENGTH = 512 * 1024;

    /** No rules: what a site without a robots.txt gets. */
    public static final RobotsTxt ALLOW_ALL = new RobotsTxt(List.of(), null);
    /** Every address disallowed: what a site gets while its robots.txt can't be reached. */
    public static final RobotsTxt DISALLOW_ALL = new RobotsTxt(List.of(Rule.of("/", false)), null);

    private final List<Rule> rules;
    private final Duration crawlDelay;

    private RobotsTxt(List<Rule> rules, Duration crawlDelay) {
        this.rules = List.copyOf(rules);
        this.crawlDelay = crawlDelay;
    }

    /**
     * What a crawler may do when fetching robots.txt didn't give a page to read. RFC 9309, section 2.3.1: a 4xx
     * status means there are no rules, while a server error (or 429, too many requests) means the crawler must stay
     * away until it can read them.
     */
    public static RobotsTxt forStatus(int status) {
        return status >= 400 && status < 500 && status != 429 ? ALLOW_ALL : DISALLOW_ALL;
    }

    /** Reads a robots.txt for the crawler whose product token this is, such as {@code siftbot}. */
    public static RobotsTxt parse(String text, String productToken) {
        if (text.length() > MAX_LENGTH) text = text.substring(0, MAX_LENGTH);
        if (text.startsWith("\uFEFF")) text = text.substring(1);
        List<Group> groups = new ArrayList<>();
        Group current = null;
        boolean afterAgent = false; // the last line that counts was a user-agent line
        for (String line : text.split("\r\n|\r|\n")) {
            int hash = line.indexOf('#');
            if (hash >= 0) line = line.substring(0, hash);
            int colon = line.indexOf(':');
            if (colon < 0) continue;
            String key = line.substring(0, colon).strip().toLowerCase(Locale.ROOT);
            String value = line.substring(colon + 1).strip();
            switch (key) {
                case "user-agent", "useragent", "user agent" -> {
                    if (current == null || !afterAgent) {
                        current = new Group();
                        groups.add(current);
                    }
                    current.agents.add(value);
                    afterAgent = true;
                }
                case "allow", "disallow" -> {
                    if (current != null && !value.isEmpty()) current.rules.add(Rule.of(value, key.equals("allow")));
                    afterAgent = false;
                }
                case "crawl-delay" -> {
                    if (current != null && current.crawlDelay == null) current.crawlDelay = delay(value);
                    afterAgent = false;
                }
                default -> { } // Sitemap and anything else the RFC doesn't define
            }
        }
        List<Group> chosen = new ArrayList<>();
        for (Group group : groups) {
            if (group.agents.stream().anyMatch(agent -> token(agent).equalsIgnoreCase(productToken))) chosen.add(group);
        }
        if (chosen.isEmpty()) {
            for (Group group : groups) {
                if (group.agents.contains("*")) chosen.add(group);
            }
        }
        List<Rule> rules = new ArrayList<>();
        Duration crawlDelay = null;
        for (Group group : chosen) {
            rules.addAll(group.rules);
            if (crawlDelay == null) crawlDelay = group.crawlDelay;
        }
        return new RobotsTxt(rules, crawlDelay);
    }

    /** Whether the crawler may fetch an address with this path and query, as {@link Url#pathAndQuery()} gives it. */
    public boolean allows(String pathAndQuery) {
        if (pathAndQuery.equals("/robots.txt")) return true;
        Rule best = null;
        for (Rule rule : rules) {
            if (!rule.matches(pathAndQuery)) continue;
            int length = rule.pattern.length();
            if (best == null || length > best.pattern.length() || length == best.pattern.length() && rule.allow) {
                best = rule;
            }
        }
        return best == null || best.allow;
    }

    /** How long the site asks crawlers to wait between requests, if it says. */
    public Optional<Duration> crawlDelay() {
        return Optional.ofNullable(crawlDelay);
    }

    /** The product token at the start of a user-agent line: "SiftBot/1.0" names "SiftBot". */
    private static String token(String agent) {
        int end = 0;
        while (end < agent.length()) {
            char c = agent.charAt(end);
            if (!(c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c == '_' || c == '-')) break;
            end++;
        }
        return agent.substring(0, end);
    }

    private static Duration delay(String value) {
        try {
            double seconds = Double.parseDouble(value);
            if (!(seconds >= 0) || seconds > 86_400) return null;
            return Duration.ofMillis(Math.round(seconds * 1000));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static final class Group {
        final List<String> agents = new ArrayList<>();
        final List<Rule> rules = new ArrayList<>();
        Duration crawlDelay;
    }

    /**
     * An allow or disallow rule. Its pattern is split at each {@code *}, so matching is a check of the first part,
     * then a search for each later part in turn: never slower than a few scans of the address, however many
     * wildcards a hostile site puts in a rule.
     */
    private record Rule(String pattern, boolean allow, String[] parts, boolean anchored) {
        static Rule of(String raw, boolean allow) {
            String pattern = raw.startsWith("/") || raw.startsWith("*") ? raw : "/" + raw;
            pattern = Url.normalizeEscapes(pattern, true);
            boolean anchored = pattern.endsWith("$");
            String body = anchored ? pattern.substring(0, pattern.length() - 1) : pattern;
            return new Rule(pattern, allow, body.split("\\*", -1), anchored);
        }

        boolean matches(String path) {
            if (!path.startsWith(parts[0])) return false;
            if (parts.length == 1) return !anchored || path.length() == parts[0].length();
            int at = parts[0].length();
            for (int i = 1; i < parts.length - 1; i++) {
                int found = path.indexOf(parts[i], at);
                if (found < 0) return false;
                at = found + parts[i].length();
            }
            String last = parts[parts.length - 1];
            return anchored ? path.length() - last.length() >= at && path.endsWith(last) : path.indexOf(last, at) >= 0;
        }
    }
}
