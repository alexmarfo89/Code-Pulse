package com.codepulse.sse;

import java.time.Duration;

import com.codepulse.config.CodePulseProperties;
import com.codepulse.domain.AnalysisFrame;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Flux;

/**
 * Streams completed analyses to subscribers as server-sent events.
 *
 * <p>In production the only subscriber is the Go gateway, which holds one
 * upstream subscription and fans frames out to browsers over WebSocket. The
 * endpoint stays usable directly with {@code curl} for debugging.
 */
@RestController
@RequestMapping("/api")
public class SseController {

    private static final Logger log = LoggerFactory.getLogger(SseController.class);

    private static final String EVENT_ANALYSIS = "analysis";
    private static final String EVENT_HEARTBEAT = "heartbeat";

    private final AnalysisStream stream;
    private final Duration heartbeat;

    public SseController(AnalysisStream stream, CodePulseProperties properties) {
        this.stream = stream;
        this.heartbeat = properties.sse().heartbeat();
    }

    /**
     * Live analysis stream.
     *
     * <p>Heartbeats are interleaved because an idle SSE connection is
     * indistinguishable from a dead one to intermediate proxies, which will
     * silently reap it after their idle timeout.
     */
    @GetMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<Object>> stream() {
        Flux<ServerSentEvent<Object>> analyses = stream.frames().map(SseController::analysisEvent);

        Flux<ServerSentEvent<Object>> heartbeats = Flux.interval(heartbeat, heartbeat)
                .map(tick -> ServerSentEvent.builder()
                        .event(EVENT_HEARTBEAT)
                        .comment("keep-alive")
                        .data((Object) tick)
                        .build());

        return Flux.merge(analyses, heartbeats)
                .doOnSubscribe(subscription -> log.info("SSE subscriber attached (total={})",
                        stream.subscriberCount()))
                .doFinally(signal -> log.info("SSE subscriber detached ({})", signal));
    }

    private static ServerSentEvent<Object> analysisEvent(AnalysisFrame frame) {
        return ServerSentEvent.builder()
                .id(frame.prEventId().toString())
                .event(EVENT_ANALYSIS)
                .data((Object) frame)
                .build();
    }
}
