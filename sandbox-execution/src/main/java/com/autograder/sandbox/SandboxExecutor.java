package com.autograder.sandbox;

import java.util.List;
import java.util.Map;

/** Runs student Python in an isolated environment. */
public interface SandboxExecutor {

    /**
     * Runs {@code main.py} once per stdin, each case in a fresh directory.
     *
     * @param files project files by relative path
     * @param stdins one entry per test case, must not be empty
     * @return one result per stdin, in the same order
     * @throws SandboxException on infrastructure failure only (container, timeout, invalid output)
     */
    List<SandboxResult> run(Map<String, String> files, List<String> stdins);
}
