package com.autograder.identity;

public enum Plan {
    BASIC(4),
    PRO(15);

    private final int maxCourses;

    Plan(int maxCourses) {
        this.maxCourses = maxCourses;
    }

    public int maxCourses() {
        return maxCourses;
    }
}
