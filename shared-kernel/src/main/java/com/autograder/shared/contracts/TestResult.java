package com.autograder.shared.contracts;

/** Outcome of one test case; hidden cases never reach the AI with their data. */
public record TestResult(String name, boolean hidden, boolean passed, boolean timedOut, int exitCode,
                         String stdin, String expectedOutput, String stdout, String stderr, long durationMs) {
}
