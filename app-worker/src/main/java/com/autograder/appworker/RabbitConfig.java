package com.autograder.appworker;

import com.autograder.shared.Queues;
import com.autograder.orchestrator.EvaluationService;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.AmqpRejectAndDontRequeueException;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.rabbit.retry.MessageRecoverer;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class RabbitConfig {

    private static final Logger log = LoggerFactory.getLogger(RabbitConfig.class);

    // ponytail: in-process retry instead of a TTL retry queue; a waiting retry holds one consumer thread
    /** Last stop after the retries: mark FAILED, then always reject so the broker dead-letters the message. */
    @Bean
    MessageRecoverer submissionRecoverer(EvaluationService evaluation) {
        return (message, cause) -> {
            try {
                evaluation.markFailed(UUID.fromString(new String(message.getBody(), StandardCharsets.UTF_8)));
            } catch (RuntimeException e) { // malformed body, or the database is down: still dead-letter it
                log.error("Could not mark a dead-lettered submission as FAILED: {}", e.toString());
            }
            throw new AmqpRejectAndDontRequeueException("Evaluation retries exhausted", cause);
        };
    }

    // Declared identically in app-api and app-worker: RabbitMQ refuses a redeclaration with other arguments.
    @Bean
    Queue submissionsQueue() {
        return QueueBuilder.durable(Queues.SUBMISSIONS)
                .deadLetterExchange("").deadLetterRoutingKey(Queues.SUBMISSIONS_DLQ).build();
    }

    @Bean
    Queue submissionsDeadLetterQueue() {
        return QueueBuilder.durable(Queues.SUBMISSIONS_DLQ).build();
    }
}
