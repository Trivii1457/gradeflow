package com.autograder.shared.contracts;

import java.util.List;

/** Validated AI review: one score per rubric criterion, in rubric order, plus line annotations. */
public record AiReview(List<RubricScore> rubric, List<Annotation> annotations, String model) {
}
