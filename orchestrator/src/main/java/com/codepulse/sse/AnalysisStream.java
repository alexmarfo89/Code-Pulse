package com.codepulse.sse;

import java.time.Duration;

import com.codepulse.config.CodePulseProperties;
import com.codepulse.domain.AnalysisFrame;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;

/**
 * Hot, multicast channel carrying completed analyses to every SSE subscriber.
 *
 * <p>The pipeline publishes here and {@link SseController} subscribes, rather
 * than the pipeline holding a reference to the controller. That keeps the web
 * layer depending on the domain instead of the reverse, and lets the pipeline
 * be tested without a servlet or WebFlux context.
 */
@Component
public class AnalysisStream {

    private static final Logger log = LoggerFactory.getLogger(AnalysisStream.class);

    private final Sinks.Many<AnalysisFrame> sink;

    public AnalysisStream(CodePulseProperties properties) {
        // autoCancel=false keeps the sink alive across periods with no
        // dashboards open; otherwise the first disconnect would terminate the
        // stream for every future subscriber.
        this.sink = Sinks.many().multicast().onBackpressureBuffer(properties.sse().bufferSize(), false);
    }

    /**
     * Publishes a completed analysis.
     *
     * <p>Emission is best effort. The pipeline is called from many threads at
     * once, so contention is expected; a frame that cannot be delivered is
     * dropped rather than retried, because the analysis is already durable in
     * Postgres and blocking the pipeline on a slow dashboard would be worse.
     */
    public void emit(AnalysisFrame frame) {
        Sinks.EmitResult result = sink.tryEmitNext(frame);
        if (result.isFailure()) {
            log.warn("dropped analysis frame for pr={} ({})", frame.prEventId(), result);
        }
    }

    /** Live frames. Each subscriber sees everything emitted after it joins. */
    public Flux<AnalysisFrame> frames() {
        return sink.asFlux();
    }

    /** Current subscriber count, exported as a gauge. */
    public int subscriberCount() {
        return sink.currentSubscriberCount();
    }

    /** Emits a heartbeat marker on the supplied interval. */
    static Flux<Long> heartbeat(Duration interval) {
        return Flux.interval(interval);
    }
}
