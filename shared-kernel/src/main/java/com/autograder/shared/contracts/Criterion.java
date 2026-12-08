package com.autograder.shared.contracts;

/** Rubric criterion; the AI scores each one by name, from 0 to maxScore. */
public record Criterion(String name, String description, int maxScore) {
}
