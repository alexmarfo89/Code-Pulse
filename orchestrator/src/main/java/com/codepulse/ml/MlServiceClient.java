package com.codepulse.ml;

import java.io.IOException;
import java.time.Duration;
import java.util.UUID;

import com.codepulse.config.CodePulseProperties;
import com.codepulse.domain.MlScore;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientRequestException;
import org.springframework.web.reactive.function.client.WebClientResponseException;

import reactor.core.publisher.Mono;
import reactor.util.retry.Retry;

/** Reactive client for the Python ML scoring service. */
@Component
public class MlServiceClient {

    private static final Logger log = LoggerFactory.getLogger(MlServiceClient.class);

    private final WebClient webClient;
    private final Duration timeout;
    private final int maxRetries;

    public MlServiceClient(WebClient mlWebClient, CodePulseProperties properties) {
        this.webClient = mlWebClient;
        this.timeout = properties.ml().timeout();
        this.maxRetries = properties.ml().maxRetries();
    }

    /**
     * Scores a diff.
     *
     * <p>Never signals an error. A model outage degrades the pull request's
     * risk score but must not fail the analysis, so transport problems resolve
     * to {@link MlScore#degraded(String)} and the frame is flagged for the UI.
     */
    public Mono<MlScore> score(UUID prEventId, String diffText, String language) {
        String prId = prEventId.toString();

        return webClient.post()
                .uri("/score")
                .bodyValue(new ScoreRequest(prId, diffText, language))
                .retrieve()
                .bodyToMono(MlScore.class)
                .retryWhen(retrySpec(prId))
                // One deadline for the whole leg, retries included. A
                // per-attempt deadline would let a retry double the stage's
                // latency and break the end-to-end budget it exists to protect.
                .timeout(timeout)
                .doOnNext(score -> log.debug("ml score received pr={} bugRisk={} complexity={}",
                        prId, score.bugRiskScore(), score.complexityScore()))
                .onErrorResume(error -> {
                    log.warn("ml scoring degraded for pr={}: {}", prId, describe(error));
                    return Mono.just(MlScore.degraded(prId));
                });
    }

    /**
     * Retries only transient faults. A 4xx means the request itself is wrong,
     * and replaying it would burn the pipeline's latency budget to get the
     * same answer.
     */
    private Retry retrySpec(String prId) {
        return Retry.backoff(maxRetries, Duration.ofMillis(120))
                .jitter(0.5d)
                .filter(MlServiceClient::isTransient)
                .doBeforeRetry(signal -> log.info("retrying ml score pr={} attempt={}",
                        prId, signal.totalRetries() + 1))
                .onRetryExhaustedThrow((spec, signal) -> signal.failure());
    }

    private static boolean isTransient(Throwable error) {
        if (error instanceof WebClientResponseException http) {
            return http.getStatusCode().is5xxServerError()
                    || http.getStatusCode().value() == 429;
        }
        // No response at all: refused, reset, or the socket read timed out.
        // WebClient wraps these, so the IOException is only the cause.
        return error instanceof WebClientRequestException || error instanceof IOException;
    }

    private static String describe(Throwable error) {
        if (error instanceof WebClientResponseException http) {
            return "HTTP " + http.getStatusCode().value() + " " + http.getResponseBodyAsString();
        }
        return error.getClass().getSimpleName() + ": " + error.getMessage();
    }
}
