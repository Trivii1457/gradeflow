package com.autograder.sandbox;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

class SandboxProviderTest {

    @Configuration
    @EnableConfigurationProperties(SandboxProperties.class)
    @Import({DockerSandboxExecutor.class, RailwaySandboxExecutor.class})
    static class Config {
    }

    private final ApplicationContextRunner runner = new ApplicationContextRunner().withUserConfiguration(Config.class);

    @Test
    void dockerIsTheDefaultAndNeedsNoToken() {
        runner.run(c -> assertThat(c.getBeansOfType(SandboxExecutor.class).values())
                .singleElement().isInstanceOf(DockerSandboxExecutor.class));
    }

    @Test
    void railwayProviderSelectsOnlyTheRailwayExecutor() {
        runner.withPropertyValues("sandbox.provider=railway", "sandbox.railway-token=t",
                        "sandbox.railway-environment-id=e")
                .run(c -> assertThat(c.getBeansOfType(SandboxExecutor.class).values())
                        .singleElement().isInstanceOf(RailwaySandboxExecutor.class));
    }

    @Test
    void railwayWithoutTokenOrEnvironmentStopsStartup() {
        runner.withPropertyValues("sandbox.provider=railway", "sandbox.railway-environment-id=e")
                .run(c -> assertThat(c.getStartupFailure()).rootCause().hasMessageContaining("RAILWAY_SANDBOX_TOKEN"));
        runner.withPropertyValues("sandbox.provider=railway", "sandbox.railway-token=t")
                .run(c -> assertThat(c.getStartupFailure()).rootCause()
                        .hasMessageContaining("RAILWAY_ENVIRONMENT_ID"));
    }

    @Test
    void unknownProviderStopsStartup() {
        runner.withPropertyValues("sandbox.provider=lambda")
                .run(c -> assertThat(c.getStartupFailure()).rootCause().hasMessageContaining("SANDBOX_PROVIDER"));
    }
}
