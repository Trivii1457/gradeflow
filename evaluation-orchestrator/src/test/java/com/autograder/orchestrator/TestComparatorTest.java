package com.autograder.orchestrator;

import static org.assertj.core.api.Assertions.assertThat;

import com.autograder.sandbox.SandboxResult;
import com.autograder.shared.contracts.TestCase;
import java.util.List;
import org.junit.jupiter.api.Test;

class TestComparatorTest {

    @Test
    void ignoresTrailingWhitespace() {
        assertThat(passes("4 \n\n", "4", 0, false)).isTrue();
    }

    @Test
    void ignoresCrlfAndTrailingSpacesOnInnerLines() {
        assertThat(passes("a  \r\nb\r\n", "a\nb", 0, false)).isTrue();
    }

    @Test
    void leadingWhitespaceMatters() {
        assertThat(passes(" 4", "4", 0, false)).isFalse();
    }

    @Test
    void innerWhitespaceMatters() {
        assertThat(passes("a  b", "a b", 0, false)).isFalse();
    }

    @Test
    void nonZeroExitFailsEvenIfOutputMatches() {
        assertThat(passes("4", "4", 1, false)).isFalse();
    }

    @Test
    void timedOutCaseFails() {
        assertThat(passes("4", "4", 0, true)).isFalse();
    }

    private static boolean passes(String stdout, String expected, int exit, boolean timedOut) {
        return TestComparator.compare(List.of(new TestCase("t", "", expected, false)),
                List.of(new SandboxResult(exit, stdout, "", 3, timedOut))).get(0).passed();
    }
}
