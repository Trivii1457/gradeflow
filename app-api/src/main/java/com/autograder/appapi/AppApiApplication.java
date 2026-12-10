package com.autograder.appapi;

import com.autograder.shared.CurrentUserProvider;
import jakarta.persistence.EntityManagerFactory;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.context.annotation.Bean;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;

// Modular monolith: scan the domain modules (com.autograder.*), not just this package.
@SpringBootApplication(scanBasePackages = "com.autograder")
@EntityScan("com.autograder")
@EnableJpaRepositories("com.autograder")
public class AppApiApplication {

    public static void main(String[] args) {
        SpringApplication.run(AppApiApplication.class, args);
    }

    /** Replaces Boot's default transaction manager in the API only; the worker is never tenant-scoped. */
    @Bean
    TenantTransactionManager transactionManager(EntityManagerFactory emf, CurrentUserProvider currentUser) {
        return new TenantTransactionManager(emf, currentUser);
    }
}
