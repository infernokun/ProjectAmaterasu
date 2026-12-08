package com.infernokun.amaterasu.services.entity.ctf;

import com.infernokun.amaterasu.models.entities.ctf.Flag;
import com.infernokun.amaterasu.models.enums.FlagType;
import lombok.extern.slf4j.Slf4j;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * Whether an answer matches a flag. A STATIC flag matches its text, trimmed, honouring its case setting. A
 * REGEX flag must match the whole trimmed answer. A flag marked surroundWithTag also matches inside the
 * lab's wrapper, e.g. CTF{answer}. Patterns are compiled once and every match has a deadline, so a
 * pathological pattern cannot hold a request thread.
 */
@Slf4j
public final class FlagMatcher {
    public static final int MAX_PATTERN_LENGTH = 500;
    static final Duration MATCH_TIMEOUT = Duration.ofMillis(50);
    private static final int CACHE_LIMIT = 2_000;

    private static final Map<String, Pattern> PATTERNS = new ConcurrentHashMap<>();

    private FlagMatcher() {
    }

    /** Thrown inside a match that ran past its deadline. */
    static final class MatchTimeout extends RuntimeException {
        MatchTimeout() {
            super(null, null, false, false);
        }
    }

    public static boolean accepts(Flag flag, String submitted, String surroundTag) {
        String answer = submitted == null ? "" : submitted.trim();
        String expected = flag.getFlag() == null ? "" : flag.getFlag().trim();
        boolean caseSensitive = Boolean.TRUE.equals(flag.getCaseSensitive());
        String[] wrapper = Boolean.TRUE.equals(flag.getSurroundWithTag()) ? FlagService.wrapperParts(surroundTag) : null;
        if (flag.effectiveType() == FlagType.REGEX) {
            if (expected.isEmpty()) {
                return false;
            }
            if (matchesPattern(expected, "", "", caseSensitive, answer)) {
                return true;
            }
            return wrapper != null && matchesPattern(expected, wrapper[0], wrapper[1], caseSensitive, answer);
        }
        if (same(expected, answer, caseSensitive)) {
            return true;
        }
        return wrapper != null && same(wrapper[0] + expected + wrapper[1], answer, caseSensitive);
    }

    /** Rejects a REGEX flag whose pattern is blank, too long or does not compile. */
    public static void requireValid(Flag flag) {
        if (flag == null || flag.effectiveType() != FlagType.REGEX) {
            return;
        }
        String pattern = flag.getFlag() == null ? "" : flag.getFlag().trim();
        if (pattern.isEmpty()) {
            throw new IllegalArgumentException("A regex flag needs a pattern");
        }
        if (pattern.length() > MAX_PATTERN_LENGTH) {
            throw new IllegalArgumentException("Keep regex flags under " + MAX_PATTERN_LENGTH + " characters");
        }
        try {
            Pattern.compile(pattern);
        } catch (PatternSyntaxException e) {
            throw new IllegalArgumentException("Invalid regex " + pattern + ": " + e.getDescription());
        }
    }

    private static boolean same(String expected, String answer, boolean caseSensitive) {
        return caseSensitive ? expected.equals(answer) : expected.equalsIgnoreCase(answer);
    }

    private static boolean matchesPattern(String pattern, String prefix, String suffix, boolean caseSensitive, String answer) {
        Pattern compiled = compiled(pattern, prefix, suffix, caseSensitive);
        if (compiled == null) {
            return false;
        }
        Matcher matcher = compiled.matcher(new Deadline(answer, System.nanoTime() + MATCH_TIMEOUT.toNanos()));
        try {
            return matcher.matches();
        } catch (MatchTimeout e) {
            log.warn("Regex flag {} took over {} ms on an answer of {} characters; counted as no match",
                    pattern, MATCH_TIMEOUT.toMillis(), answer.length());
            return false;
        } catch (StackOverflowError e) {
            log.warn("Regex flag {} overflowed the stack on an answer of {} characters", pattern, answer.length());
            return false;
        }
    }

    private static Pattern compiled(String pattern, String prefix, String suffix, boolean caseSensitive) {
        if (pattern.length() > MAX_PATTERN_LENGTH) {
            return null;
        }
        String key = (caseSensitive ? "s" : "i") + prefix.length() + ":" + prefix + suffix.length() + ":" + suffix + pattern;
        Pattern cached = PATTERNS.get(key);
        if (cached != null) {
            return cached;
        }
        try {
            String full = prefix.isEmpty() && suffix.isEmpty() ? pattern
                    : Pattern.quote(prefix) + "(?:" + pattern + ")" + Pattern.quote(suffix);
            Pattern compiledPattern = Pattern.compile(full, caseSensitive ? 0 : Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
            if (PATTERNS.size() >= CACHE_LIMIT) {
                PATTERNS.clear();
            }
            PATTERNS.put(key, compiledPattern);
            return compiledPattern;
        } catch (PatternSyntaxException e) {
            log.warn("Regex flag {} does not compile: {}", pattern, e.getDescription());
            return null;
        }
    }

    /** The answer as the regex engine reads it; every read checks the clock, so a runaway match stops. */
    private record Deadline(CharSequence text, long deadline) implements CharSequence {
        @Override
        public char charAt(int index) {
            if (System.nanoTime() > deadline) {
                throw new MatchTimeout();
            }
            return text.charAt(index);
        }

        @Override
        public int length() {
            return text.length();
        }

        @Override
        public CharSequence subSequence(int start, int end) {
            return new Deadline(text.subSequence(start, end), deadline);
        }

        @Override
        public String toString() {
            return text.toString();
        }
    }
}
