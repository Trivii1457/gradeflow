package com.autograder.shared.contracts;

/** Validated AI score for one rubric criterion; max comes from the rubric. */
public record RubricScore(String criterion, double score, int max, String comment) {
}
