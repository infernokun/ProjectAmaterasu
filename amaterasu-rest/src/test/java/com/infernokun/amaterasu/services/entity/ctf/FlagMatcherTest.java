package com.infernokun.amaterasu.services.entity.ctf;

import com.infernokun.amaterasu.models.entities.ctf.Flag;
import com.infernokun.amaterasu.models.enums.FlagType;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class FlagMatcherTest {

    private static Flag flag(String value, FlagType type, boolean caseSensitive, boolean wrap) {
        Flag flag = new Flag();
        flag.setFlag(value);
        flag.setType(type);
        flag.setCaseSensitive(caseSensitive);
        flag.setSurroundWithTag(wrap);
        return flag;
    }

    @Test
    void flagsWithoutATypeAreStatic() {
        Flag legacy = flag("secret", null, true, false);
        assertThat(FlagMatcher.accepts(legacy, " secret ", null)).isTrue();
        assertThat(FlagMatcher.accepts(legacy, "secre.", null)).isFalse();
    }

    @Test
    void aRegexMatchesTheWholeTrimmedAnswer() {
        Flag regex = flag("10\\.0\\.0\\.\\d{1,3}", FlagType.REGEX, true, false);
        assertThat(FlagMatcher.accepts(regex, " 10.0.0.42 ", null)).isTrue();
        assertThat(FlagMatcher.accepts(regex, "x10.0.0.42", null)).isFalse();
        assertThat(FlagMatcher.accepts(regex, "10.0.0.4242", null)).isFalse();
    }

    @Test
    void aRegexHonoursCaseAndTheWrapper() {
        Flag regex = flag("admin|root", FlagType.REGEX, false, true);
        assertThat(FlagMatcher.accepts(regex, "ROOT", "CTF{x}")).isTrue();
        assertThat(FlagMatcher.accepts(regex, "ctf{Admin}", "CTF{x}")).isTrue();
        assertThat(FlagMatcher.accepts(regex, "CTF{admin", "CTF{x}")).isFalse();
        // The alternation stays inside the wrapper
        assertThat(FlagMatcher.accepts(regex, "CTF{admin", "CTF{x}")).isFalse();
        regex.setCaseSensitive(true);
        assertThat(FlagMatcher.accepts(regex, "ROOT", "CTF{x}")).isFalse();
    }

    @Test
    void wrapperCharactersAreLiteral() {
        Flag regex = flag("a+", FlagType.REGEX, true, true);
        assertThat(FlagMatcher.accepts(regex, "x.y(aaa)", "x.y(?)")).isTrue();
        assertThat(FlagMatcher.accepts(regex, "xzy(aaa)", "x.y(?)")).isFalse();
    }

    @Test
    void aCatastrophicPatternGivesUpInsteadOfHanging() {
        Flag evil = flag("(a+)+$", FlagType.REGEX, true, false);
        String answer = "a".repeat(40) + "!";
        long started = System.nanoTime();
        assertThat(FlagMatcher.accepts(evil, answer, null)).isFalse();
        assertThat((System.nanoTime() - started) / 1_000_000).isLessThan(2_000);
    }

    @Test
    void invalidLongOrBlankPatternsAreRejected() {
        assertThatThrownBy(() -> FlagMatcher.requireValid(flag("([a-z]", FlagType.REGEX, true, false)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Invalid regex");
        assertThatThrownBy(() -> FlagMatcher.requireValid(flag("a".repeat(FlagMatcher.MAX_PATTERN_LENGTH + 1), FlagType.REGEX, true, false)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> FlagMatcher.requireValid(flag(" ", FlagType.REGEX, true, false)))
                .isInstanceOf(IllegalArgumentException.class);
        // A static flag may contain anything
        FlagMatcher.requireValid(flag("([a-z]", FlagType.STATIC, true, false));
    }
}
