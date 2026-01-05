package com.codepulse.api;

import io.micrometer.core.instrument.Counter;
import io.micrometer.prometheus.PrometheusConfig;
import io.micrometer.prometheus.PrometheusMeterRegistry;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import reactor.test.StepVerifier;

import static org.assertj.core.api.Assertions.assertThat;

class MetricsControllerTest {

    @Test
    @DisplayName("renders the registry in Prometheus text format")
    void rendersRegistry() {
        PrometheusMeterRegistry registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        Counter.builder("codepulse.test.events").register(registry).increment(3);

        StepVerifier.create(new MetricsController(registry).scrape())
                .assertNext(body -> {
                    assertThat(body).contains("# TYPE codepulse_test_events_total counter");
                    assertThat(body).contains("codepulse_test_events_total 3.0");
                })
                .verifyComplete();
    }
}
