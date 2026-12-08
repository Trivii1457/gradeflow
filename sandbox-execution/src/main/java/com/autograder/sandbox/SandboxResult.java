package com.autograder.sandbox;

/** Controlled outcome of one test case run in the sandbox. */
public record SandboxResult(int exitCode, String stdout, String stderr, long durationMilliseconds,
                            boolean timedOut) {
}
