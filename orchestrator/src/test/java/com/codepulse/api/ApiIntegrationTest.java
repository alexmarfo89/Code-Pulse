package com.codepulse.api;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import com.codepulse.config.CodePulseProperties;
import com.codepulse.config.SecurityConfig;
import com.codepulse.db.AnalysisRepository;
import com.codepulse.db.PrEventRepository;
import com.codepulse.domain.AnalysisFrame;
import com.codepulse.domain.AnalysisResult;
import com.codepulse.domain.CoverageDelta;
import com.codepulse.domain.MlScore;
import com.codepulse.domain.PrEvent;
import com.codepulse.domain.PrEventRequest;
import com.codepulse.domain.StageTrace;
import com.codepulse.domain.StaticAnalysisReport;
import com.codepulse.pipeline.PipelineOrchestrator;
import com.codepulse.sse.AnalysisStream;
import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;

import io.micrometer.prometheus.PrometheusConfig;
import io.micrometer.prometheus.PrometheusMeterRegistry;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.mockito.Mockito;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.autoconfigure.web.reactive.WebFluxTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.reactive.server.WebTestClient;

import reactor.core.publisher.Mono;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * HTTP-level integration tests: the real security filter chain, JWT decoder,
 * controllers, validation and JSON serialisation, wired by Spring exactly as
 * in production, with only the persistence and pipeline beans replaced.
 */
@WebFluxTest(
        controllers = {
            AnalysisController.class, PrEventController.class, HealthController.class,
            MetricsController.class
        },
        properties = "codepulse.jwt.secret=" + ApiIntegrationTest.SECRET)
@Import({SecurityConfig.class, ApiIntegrationTest.Beans.class})
class ApiIntegrationTest {

    static final String SECRET = "integration-test-secret-at-least-32-bytes";
    private static final String ISSUER = "codepulse-gateway";

    @TestConfiguration
    @EnableConfigurationProperties(CodePulseProperties.class)
    static class Beans {
        @Bean
        PrometheusMeterRegistry prometheusMeterRegistry() {
            return new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        }
    }

    @Autowired private WebTestClient client;

    @MockBean private AnalysisRepository analysisRepository;
    @MockBean private PrEventRepository prEventRepository;
    @MockBean private PipelineOrchestrator pipeline;
    @MockBean private AnalysisStream analysisStream;

    // @MockBean's automatic reset did not isolate the @Nested classes here, so
    // interactions from one test leaked into the next one's verify().
    @BeforeEach
    void resetMocks() {
        Mockito.reset(analysisRepository, prEventRepository, pipeline, analysisStream);
    }

    private static String token(String issuer, Instant expiresAt) {
        try {
            SignedJWT jwt = new SignedJWT(
                    new JWSHeader(JWSAlgorithm.HS256),
                    new JWTClaimsSet.Builder()
                            .subject("gateway")
                            .issuer(issuer)
                            .issueTime(Date.from(Instant.now().minusSeconds(5)))
                            .expirationTime(Date.from(expiresAt))
                            .build());
            jwt.sign(new MACSigner(SECRET.getBytes(StandardCharsets.UTF_8)));
            return jwt.serialize();
        } catch (JOSEException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String validToken() {
        return token(ISSUER, Instant.now().plusSeconds(300));
    }

    private static AnalysisResult storedResult(UUID prEventId) {
        AnalysisResult result = AnalysisResult.merge(
                prEventId,
                new MlScore(prEventId.toString(), 0.81, 0.4, List.of(), true, false),
                StaticAnalysisReport.empty(),
                CoverageDelta.unavailable());
        result.setStages(List.of(StageTrace.ok("ml", 640, "bug risk 0.81")));
        return result;
    }

    @Nested
    @DisplayName("public endpoints")
    class PublicEndpoints {

        @Test
        @DisplayName("health needs no token")
        void health() {
            client.get().uri("/health").exchange()
                    .expectStatus().isOk()
                    .expectBody().jsonPath("$.status").isEqualTo("ok");
        }

        @Test
        @DisplayName("metrics are scrapeable without a token, in Prometheus text format")
        void metrics() {
            client.get().uri("/metrics").exchange()
                    .expectStatus().isOk()
                    .expectHeader().contentTypeCompatibleWith(MediaType.TEXT_PLAIN);
        }
    }

    @Nested
    @DisplayName("authentication")
    class Authentication {

        @Test
        @DisplayName("rejects API calls without a token")
        void missingToken() {
            client.get().uri("/api/analysis").exchange().expectStatus().isUnauthorized();
        }

        @Test
        @DisplayName("rejects a token from a different issuer even with a valid signature")
        void wrongIssuer() {
            client.get().uri("/api/analysis")
                    .headers(h -> h.setBearerAuth(token("someone-else", Instant.now().plusSeconds(300))))
                    .exchange()
                    .expectStatus().isUnauthorized();
        }

        @Test
        @DisplayName("rejects an expired token")
        void expiredToken() {
            client.get().uri("/api/analysis")
                    .headers(h -> h.setBearerAuth(token(ISSUER, Instant.now().minusSeconds(3600))))
                    .exchange()
                    .expectStatus().isUnauthorized();
        }

        @Test
        @DisplayName("denies paths outside the API even when authenticated")
        void unknownPathDenied() {
            client.get().uri("/internal/secrets")
                    .headers(h -> h.setBearerAuth(validToken()))
                    .exchange()
                    .expectStatus().isForbidden();
        }
    }

    @Nested
    @DisplayName("analysis API")
    class AnalysisApi {

        @Test
        @DisplayName("returns an analysis by PR event id, including its stage trace")
        void byPrEventId() {
            UUID id = UUID.randomUUID();
            PrEvent event = new PrEvent(4242L, "acme/api", "+x");
            ReflectionTestUtils.setField(event, "id", id);
            when(analysisRepository.findByPrEventId(id)).thenReturn(Optional.of(storedResult(id)));
            when(prEventRepository.findById(id)).thenReturn(Optional.of(event));

            client.get().uri("/api/analysis/{id}", id)
                    .headers(h -> h.setBearerAuth(validToken()))
                    .exchange()
                    .expectStatus().isOk()
                    .expectBody()
                    .jsonPath("$.repo").isEqualTo("acme/api")
                    .jsonPath("$.githubPrId").isEqualTo(4242)
                    .jsonPath("$.bugRiskScore").isEqualTo(0.81)
                    .jsonPath("$.stages[0].stage").isEqualTo("ml")
                    .jsonPath("$.stages[0].durationMs").isEqualTo(640);
        }

        @Test
        @DisplayName("answers 404 for an unknown pull request")
        void unknown() {
            when(analysisRepository.findByGithubPrId(any(Long.class), any())).thenReturn(List.of());

            client.get().uri("/api/analysis/{id}", 999)
                    .headers(h -> h.setBearerAuth(validToken()))
                    .exchange()
                    .expectStatus().isNotFound();
        }
    }

    @Nested
    @DisplayName("PR event ingestion")
    class Ingestion {

        @Test
        @DisplayName("accepts a valid event and replies 202 with the finished frame")
        void accepts() {
            UUID id = UUID.randomUUID();
            when(pipeline.process(any(PrEventRequest.class))).thenReturn(Mono.just(new AnalysisFrame(
                    id, 7L, "acme/api", 0.3, 0.2, List.of(), CoverageDelta.unavailable(),
                    List.of(StageTrace.skipped("ml", "disabled")), 420L, Instant.now())));

            client.post().uri("/api/pr-events")
                    .headers(h -> h.setBearerAuth(validToken()))
                    .contentType(MediaType.APPLICATION_JSON)
                    .bodyValue("{\"github_pr_id\":7,\"repo\":\"acme/api\",\"diff_text\":\"+x\",\"language\":\"go\"}")
                    .exchange()
                    .expectStatus().isAccepted()
                    .expectBody()
                    .jsonPath("$.pipelineMs").isEqualTo(420)
                    .jsonPath("$.stages[0].status").isEqualTo("skipped");
        }

        @Test
        @DisplayName("rejects an invalid event before it reaches the pipeline")
        void rejectsInvalid() {
            client.post().uri("/api/pr-events")
                    .headers(h -> h.setBearerAuth(validToken()))
                    .contentType(MediaType.APPLICATION_JSON)
                    .bodyValue("{\"github_pr_id\":-1,\"repo\":\"\",\"diff_text\":\"\"}")
                    .exchange()
                    .expectStatus().isBadRequest();

            verify(pipeline, never()).process(any());
        }
    }
}
