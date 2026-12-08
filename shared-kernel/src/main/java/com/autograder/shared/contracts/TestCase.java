package com.autograder.shared.contracts;

/** Teacher-defined case: the program runs with stdin and its stdout is compared to expectedOutput. */
public record TestCase(String name, String stdin, String expectedOutput, boolean hidden) {
}
