package com.codepulse.metrics;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import com.codepulse.domain.StageTrace;
import com.codepulse.sse.AnalysisStream;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;

import org.springframework.stereotype.Component;

/**
 * Micrometer instrumentation for the analysis pipeline.
 *
 * <p>Timers publish full histograms rather than pre-computed client-side
 * percentiles: aggregating quantiles across orchestrator replicas is not
 * mathematically valid, so the buckets are exported and Prometheus computes
 * the quantiles at query time.
 */
@Component
public class PipelineMetrics {

    private static final String PIPELINE_TIMER = "codepulse.pipeline.duration";
    private static final String STAGE_TIMER = "codepulse.pipeline.stage.duration";
    private static final String STAGE_DEGRADED = "codepulse.pipeline.stage.degraded";
    private static final String BUG_RISK_SUMMARY = "codepulse.bug.risk.score";
    private static final String SSE_SUBSCRIBERS = "codepulse.sse.subscribers";

    /** Mirrors the published SLO so Grafana can draw the target line. */
    private static final Duration[] PIPELINE_SLOS = {
        Duration.ofMillis(500),
        Duration.ofMillis(1000),
        Duration.ofMillis(1600),
        Duration.ofMillis(2000),
        Duration.ofMillis(3000),
        Duration.ofMillis(5000),
    };

    private final MeterRegistry registry;
    private final Timer pipelineTimer;
    private final DistributionSummary bugRiskSummary;

    private final Map<String, Timer> stageTimers = new ConcurrentHashMap<>();
    private final Map<String, Counter> degradedCounters = new ConcurrentHashMap<>();

    public PipelineMetrics(MeterRegistry registry, AnalysisStream analysisStream) {
        this.registry = registry;

        this.pipelineTimer = Timer.builder(PIPELINE_TIMER)
                .description("End-to-end analysis pipeline latency")
                .publishPercentileHistogram()
                .serviceLevelObjectives(PIPELINE_SLOS)
                .minimumExpectedValue(Duration.ofMillis(50))
                .maximumExpectedValue(Duration.ofSeconds(30))
                .register(registry);

        this.bugRiskSummary = DistributionSummary.builder(BUG_RISK_SUMMARY)
                .description("Distribution of predicted bug-risk scores")
                .publishPercentileHistogram()
                .minimumExpectedValue(0.0)
                .maximumExpectedValue(1.0)
                .scale(1.0)
                .register(registry);

        Gauge.builder(SSE_SUBSCRIBERS, analysisStream, AnalysisStream::subscriberCount)
                .description("Active SSE subscribers on the orchestrator")
                .register(registry);
    }

    /** Records one completed pipeline run and everything derived from it. */
    public void record(long pipelineMs, double bugRiskScore, List<StageTrace> stages) {
        pipelineTimer.record(Duration.ofMillis(pipelineMs));
        bugRiskSummary.record(bugRiskScore);

        for (StageTrace stage : stages) {
            stageTimer(stage.stage()).record(Duration.ofMillis(stage.durationMs()));
            if (!StageTrace.STATUS_OK.equals(stage.status())) {
                degradedCounter(stage.stage()).increment();
            }
        }
    }

    private Timer stageTimer(String stage) {
        return stageTimers.computeIfAbsent(stage, name -> Timer.builder(STAGE_TIMER)
                .description("Per-stage analysis latency")
                .tag("stage", name)
                .publishPercentileHistogram()
                .minimumExpectedValue(Duration.ofMillis(10))
                .maximumExpectedValue(Duration.ofSeconds(30))
                .register(registry));
    }

    private Counter degradedCounter(String stage) {
        return degradedCounters.computeIfAbsent(stage, name -> Counter.builder(STAGE_DEGRADED)
                .description("Pipeline stages that completed in a degraded state")
                .tag("stage", name)
                .register(registry));
    }
}
