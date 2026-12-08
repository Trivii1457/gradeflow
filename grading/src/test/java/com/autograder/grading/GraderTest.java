package com.autograder.grading;

import static org.assertj.core.api.Assertions.assertThat;

import com.autograder.shared.contracts.AiReview;
import com.autograder.shared.contracts.Report;
import com.autograder.shared.contracts.RubricScore;
import com.autograder.shared.contracts.TestResult;
import java.math.BigDecimal;
import java.util.List;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

class GraderTest {

    @Test
    void weightsTestsAndRubric() {
        Report report = Grader.grade(70, tests(8, 10), review(4));
        assertThat(report.finalScore()).isEqualByComparingTo("4.00");
        assertThat(report.testsPassed()).isEqualTo(8);
        assertThat(report.testsTotal()).isEqualTo(10);
    }

    @Test
    void roundsHalfUpToTwoDecimals() {
        assertThat(Grader.grade(70, tests(1, 3), review(0)).finalScore()).isEqualTo(new BigDecimal("1.17"));
    }

    @Test
    void weightZeroUsesOnlyTheRubric() {
        assertThat(Grader.grade(0, tests(0, 4), review(4)).finalScore()).isEqualByComparingTo("4.00");
    }

    @Test
    void weightHundredUsesOnlyTheTests() {
        assertThat(Grader.grade(100, tests(1, 4), review(0)).finalScore()).isEqualByComparingTo("1.25");
    }

    @Test
    void everythingRightIsFive() {
        assertThat(Grader.grade(70, tests(4, 4), review(5)).finalScore()).isEqualByComparingTo("5.00");
    }

    @Test
    void nothingRightIsZero() {
        assertThat(Grader.grade(70, tests(0, 4), review(0)).finalScore()).isEqualByComparingTo("0.00");
    }

    @Test
    void usesDecimalTextOfTheScores() {
        // 0.1 + 0.2 as doubles is 0.30000000000000004; as decimal text it is 0.3 of 2, so 5 x 0.15 = 0.75
        AiReview review = new AiReview(List.of(new RubricScore("a", 0.1, 1, ""), new RubricScore("b", 0.2, 1, "")),
                List.of(), "m");
        assertThat(Grader.grade(0, tests(0, 1), review).finalScore()).isEqualTo(new BigDecimal("0.75"));
    }

    private static List<TestResult> tests(int passed, int total) {
        return IntStream.range(0, total).mapToObj(i -> new TestResult("t" + i, false, i < passed, false, 0,
                "", "", "", "", 1)).toList();
    }

    private static AiReview review(double score) {
        return new AiReview(List.of(new RubricScore("c", score, 5, "")), List.of(), "m");
    }
}
