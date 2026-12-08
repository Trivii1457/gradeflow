package com.autograder.aievaluation;

/** The AI answer is unusable (transport, shape or validation); the caller may retry. */
public class AiEvaluationException extends RuntimeException {

    public AiEvaluationException(String message) {
        super(message);
    }
}
