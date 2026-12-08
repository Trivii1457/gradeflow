package com.autograder.shared;

/** Names of the RabbitMQ destinations shared by app-api (producer) and app-worker (consumer). */
public final class Queues {
    // Renamed from "gradeflow.submissions": RabbitMQ cannot add arguments (the dead-letter route) to an existing queue.
    public static final String SUBMISSIONS = "submissions.evaluate";
    public static final String SUBMISSIONS_DLQ = "submissions.evaluate.dlq";

    private Queues() {
    }
}
