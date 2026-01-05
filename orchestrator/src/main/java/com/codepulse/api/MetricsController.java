package com.codepulse.api;

import io.micrometer.prometheus.PrometheusMeterRegistry;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * Prometheus scrape endpoint at {@code /metrics}, matching the gateway and the
 * ML service so every CodePulse service is scraped at the same path.
 *
 * <p>Serves the same registry as {@code /actuator/prometheus}, which stays
 * available for tooling that expects the Spring Boot default.
 */
@RestController
public class MetricsController {

    /** Prometheus text exposition format, version 0.0.4. */
    static final String CONTENT_TYPE = "text/plain; version=0.0.4; charset=utf-8";

    private final PrometheusMeterRegistry registry;

    public MetricsController(PrometheusMeterRegistry registry) {
        this.registry = registry;
    }

    @GetMapping(value = "/metrics", produces = CONTENT_TYPE)
    public Mono<String> scrape() {
        // Rendering walks every meter; keep it off the event loop.
        return Mono.fromCallable(registry::scrape).subscribeOn(Schedulers.boundedElastic());
    }
}
