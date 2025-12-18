package com.codepulse.metrics;

import java.util.List;
import java.util.concurrent.TimeUnit;

import com.codepulse.TestProperties;
import com.codepulse.domain.StageTrace;
import com.codepulse.sse.AnalysisStream;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class PipelineMetricsTest {

    private SimpleMeterRegistry registry;
    private PipelineMetrics metrics;

    @BeforeEach
    void setUp() {
        registry = new SimpleMeterRegistry();
        metrics = new PipelineMetrics(registry, new AnalysisStream(TestProperties.defaults()));
    }

    @Test
    @DisplayName("records stage latency and counts degraded stages")
    void recordsStagesAndDegradations() {
        metrics.record(900, 0.4, List.of(
                StageTrace.ok("ml", 700, "ok"),
                StageTrace.degraded("coverage", 50, "no report")));

        assertThat(registry.get("codepulse.pipeline.duration").timer().count()).isEqualTo(1);
        assertThat(registry.get("codepulse.pipeline.stage.duration").tag("stage", "ml").timer()
                .totalTime(TimeUnit.MILLISECONDS)).isEqualTo(700);
        assertThat(registry.get("codepulse.pipeline.stage.degraded").tag("stage", "coverage").counter()
                .count()).isEqualTo(1);
        assertThat(registry.find("codepulse.pipeline.stage.degraded").tag("stage", "ml").counter()).isNull();
    }

    @Test
    @DisplayName("bug-risk scores of exactly zero are accepted")
    void recordsZeroRisk() {
        metrics.record(100, 0.0, List.of());
        metrics.record(100, 1.0, List.of());

        assertThat(registry.get("codepulse.bug.risk.score").summary().count()).isEqualTo(2);
        assertThat(registry.get("codepulse.bug.risk.score").summary().max()).isEqualTo(1.0);
    }

    @Test
    @DisplayName("a skipped stage is neither timed nor counted as degraded")
    void ignoresSkippedStages() {
        metrics.record(300, 0.0, List.of(
                StageTrace.skipped("ml", "disabled"),
                StageTrace.ok("static", 280, "clean")));

        assertThat(registry.find("codepulse.pipeline.stage.duration").tag("stage", "ml").timer()).isNull();
        assertThat(registry.find("codepulse.pipeline.stage.degraded").tag("stage", "ml").counter()).isNull();
        assertThat(registry.get("codepulse.pipeline.stage.duration").tag("stage", "static").timer().count())
                .isEqualTo(1);
    }
}
