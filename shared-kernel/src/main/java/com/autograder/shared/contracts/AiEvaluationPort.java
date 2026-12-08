package com.autograder.shared.contracts;

import java.util.List;
import java.util.Map;

/** Rubric review of a submission by an AI model. */
public interface AiEvaluationPort {

    /** @throws RuntimeException when the model's answer is unusable; the caller may retry */
    AiReview review(String statement, Map<String, String> files, List<Criterion> rubric,
                    List<TestResult> tests);
}
