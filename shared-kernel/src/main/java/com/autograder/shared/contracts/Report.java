package com.autograder.shared.contracts;

import java.math.BigDecimal;
import java.util.List;

/** Final outcome of a graded submission; keeps every detail, hidden cases included. */
public record Report(BigDecimal finalScore, int testsPassed, int testsTotal, List<TestResult> tests,
                     List<RubricScore> rubric, List<Annotation> annotations, String model) {
}
