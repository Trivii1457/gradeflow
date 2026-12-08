package com.autograder.orchestrator;

import com.autograder.sandbox.SandboxResult;
import com.autograder.shared.contracts.TestCase;
import com.autograder.shared.contracts.TestResult;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;

public final class TestComparator {

    private TestComparator() {
    }

    /** Results come in the same order as the cases. */
    public static List<TestResult> compare(List<TestCase> cases, List<SandboxResult> results) {
        if (cases.size() != results.size()) {
            throw new IllegalArgumentException("Expected " + cases.size() + " results, got " + results.size());
        }
        List<TestResult> out = new ArrayList<>();
        for (int i = 0; i < cases.size(); i++) {
            TestCase c = cases.get(i);
            SandboxResult r = results.get(i);
            boolean passed = r.exitCode() == 0 && !r.timedOut()
                    && normalize(r.stdout()).equals(normalize(c.expectedOutput()));
            out.add(new TestResult(c.name(), c.hidden(), passed, r.timedOut(), r.exitCode(), c.stdin(),
                    c.expectedOutput(), r.stdout(), r.stderr(), r.durationMilliseconds()));
        }
        return out;
    }

    // CRLF, trailing spaces of each line and trailing blank lines do not matter; leading and inner ones do.
    private static String normalize(String text) {
        return Arrays.stream(text.split("\n", -1)).map(String::stripTrailing)
                .collect(Collectors.joining("\n")).stripTrailing();
    }
}
