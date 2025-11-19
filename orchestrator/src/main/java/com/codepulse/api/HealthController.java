package com.codepulse.api;

import java.time.Instant;
import java.util.Map;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Mono;

/**
 * Lightweight liveness endpoint.
 *
 * <p>This sits alongside the Actuator health group rather than replacing it:
 * container probes need an unauthenticated, dependency-free answer to "is the
 * process up", while {@code /actuator/health} reports the deeper readiness
 * view including the database.
 */
@RestController
public class HealthController {

    private final String applicationName;
    private final String version;

    public HealthController(
            @Value("${spring.application.name:orchestrator}") String applicationName,
            @Value("${codepulse.version:1.0.0}") String version) {
        this.applicationName = applicationName;
        this.version = version;
    }

    @GetMapping(value = "/health", produces = MediaType.APPLICATION_JSON_VALUE)
    public Mono<Map<String, Object>> health() {
        return Mono.just(Map.of(
                "status", "ok",
                "service", applicationName,
                "version", version,
                "time", Instant.now().toString()));
    }
}
