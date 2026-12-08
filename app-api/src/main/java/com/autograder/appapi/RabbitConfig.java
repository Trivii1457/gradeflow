package com.autograder.appapi;

import com.autograder.shared.Queues;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class RabbitConfig {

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
