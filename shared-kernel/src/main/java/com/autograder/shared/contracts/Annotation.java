package com.autograder.shared.contracts;

/** Observation on a real source line; category is PERFORMANCE, STYLE, LOGIC_ERROR or SECURITY. */
public record Annotation(String file, int line, String category, String snippet, String suggestion) {
}
