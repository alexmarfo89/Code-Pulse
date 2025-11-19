package com.codepulse;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

/**
 * Entry point for the CodePulse orchestrator.
 *
 * <p>The service runs on WebFlux: a pull request fans out to the ML scorer,
 * the static analysers and the coverage differ concurrently, and results are
 * pushed to subscribers over SSE as soon as they merge.
 */
@SpringBootApplication
@ConfigurationPropertiesScan
public class OrchestratorApplication {

    public static void main(String[] args) {
        SpringApplication.run(OrchestratorApplication.class, args);
    }
}
