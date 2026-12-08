package com.autograder.grading;

import com.autograder.shared.contracts.AiReview;
import com.autograder.shared.contracts.Report;
import com.autograder.shared.contracts.RubricScore;
import com.autograder.shared.contracts.TestResult;
import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.util.List;

public final class Grader {

    private Grader() {
    }

    /** final = 5 x (w x passed/total + (1 - w) x sum(score)/sum(max)), rounded once at the end. */
    public static Report grade(int testsWeight, List<TestResult> tests, AiReview review) {
        BigDecimal w = BigDecimal.valueOf(testsWeight, 2);
        int passed = (int) tests.stream().filter(TestResult::passed).count();
        BigDecimal testsRatio = ratio(BigDecimal.valueOf(passed), BigDecimal.valueOf(tests.size()));
        // valueOf(double) goes through the decimal text, so 0.1 stays 0.1
        BigDecimal score = review.rubric().stream().map(r -> BigDecimal.valueOf(r.score()))
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal max = BigDecimal.valueOf(review.rubric().stream().mapToInt(RubricScore::max).sum());
        BigDecimal rubricRatio = ratio(score, max);
        BigDecimal result = BigDecimal.valueOf(5)
                .multiply(w.multiply(testsRatio).add(BigDecimal.ONE.subtract(w).multiply(rubricRatio)))
                .setScale(2, RoundingMode.HALF_UP);
        return new Report(result, passed, tests.size(), tests, review.rubric(), review.annotations(),
                review.model());
    }

    private static BigDecimal ratio(BigDecimal part, BigDecimal whole) {
        return whole.signum() == 0 ? BigDecimal.ZERO : part.divide(whole, MathContext.DECIMAL128);
    }
}
