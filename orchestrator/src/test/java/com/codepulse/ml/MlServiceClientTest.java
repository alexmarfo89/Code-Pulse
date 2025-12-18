package com.codepulse.ml;

import java.io.IOException;
import java.time.Duration;
import java.util.UUID;

import com.codepulse.TestProperties;
import com.codepulse.config.CodePulseProperties;
import com.codepulse.config.WebClientConfig;
import com.codepulse.domain.MlScore;

import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import okhttp3.mockwebserver.SocketPolicy;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import reactor.test.StepVerifier;

import static org.assertj.core.api.Assertions.assertThat;

class MlServiceClientTest {

    private MockWebServer server;

    @BeforeEach
    void startServer() throws IOException {
        server = new MockWebServer();
        server.start();
    }

    @AfterEach
    void stopServer() throws IOException {
        server.shutdown();
    }

    private MlServiceClient clientWith(Duration timeout, int retries) {
        CodePulseProperties properties = TestProperties.withMlBaseUrl(
                server.url("/").toString(), timeout, retries);
        WebClientConfig config = new WebClientConfig();
        return new MlServiceClient(
                config.mlWebClient(properties, config.mlConnectionProvider()), properties);
    }

    @Test
    @DisplayName("deserialises a snake_case scoring response")
    void parsesScoringResponse() throws InterruptedException {
        server.enqueue(new MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody("""
                        {
                          "pr_id": "6f1b5a7e-0000-4000-8000-000000000000",
                          "bug_risk_score": 0.81,
                          "complexity_score": 0.42,
                          "issues": [
                            {"tool": "codebert", "rule": "high-churn", "severity": "warning",
                             "file": "src/Main.java", "line": 12, "message": "dense change"}
                          ],
                          "embedding_stored": true
                        }
                        """));

        UUID prId = UUID.fromString("6f1b5a7e-0000-4000-8000-000000000000");

        StepVerifier.create(clientWith(Duration.ofSeconds(5), 0).score(prId, "diff", "java"))
                .assertNext(score -> {
                    assertThat(score.bugRiskScore()).isEqualTo(0.81);
                    assertThat(score.complexityScore()).isEqualTo(0.42);
                    assertThat(score.embeddingStored()).isTrue();
                    assertThat(score.degraded()).isFalse();
                    assertThat(score.issues()).singleElement()
                            .satisfies(issue -> assertThat(issue.rule()).isEqualTo("high-churn"));
                })
                .verifyComplete();

        RecordedRequest request = server.takeRequest();
        assertThat(request.getPath()).isEqualTo("/score");
        assertThat(request.getBody().readUtf8())
                .contains("\"pr_id\"")
                .contains("\"diff_text\"")
                .contains("\"language\":\"java\"");
    }

    @Test
    @DisplayName("degrades instead of failing when the model returns 5xx")
    void degradesOnServerError() {
        server.enqueue(new MockResponse().setResponseCode(500));
        server.enqueue(new MockResponse().setResponseCode(500));

        StepVerifier.create(clientWith(Duration.ofSeconds(5), 1).score(UUID.randomUUID(), "diff", "java"))
                .assertNext(score -> {
                    assertThat(score.degraded()).isTrue();
                    assertThat(score.bugRiskScore()).isZero();
                })
                .verifyComplete();
    }

    @Test
    @DisplayName("retries a transient 5xx and succeeds on the second attempt")
    void retriesTransientFailures() {
        server.enqueue(new MockResponse().setResponseCode(503));
        server.enqueue(new MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody("""
                        {"pr_id":"x","bug_risk_score":0.2,"complexity_score":0.1,
                         "issues":[],"embedding_stored":false}
                        """));

        StepVerifier.create(clientWith(Duration.ofSeconds(5), 1).score(UUID.randomUUID(), "diff", "java"))
                .assertNext(score -> {
                    assertThat(score.degraded()).isFalse();
                    assertThat(score.bugRiskScore()).isEqualTo(0.2);
                })
                .verifyComplete();

        assertThat(server.getRequestCount()).isEqualTo(2);
    }

    @Test
    @DisplayName("does not retry a 4xx, because replaying it cannot change the answer")
    void doesNotRetryClientErrors() {
        server.enqueue(new MockResponse().setResponseCode(422));

        StepVerifier.create(clientWith(Duration.ofSeconds(5), 3).score(UUID.randomUUID(), "diff", "java"))
                .assertNext(score -> assertThat(score.degraded()).isTrue())
                .verifyComplete();

        assertThat(server.getRequestCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("degrades when the model exceeds its latency budget")
    void degradesOnTimeout() {
        server.enqueue(new MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody("{\"pr_id\":\"x\",\"bug_risk_score\":0.5,\"complexity_score\":0.5,\"issues\":[]}")
                .setBodyDelay(2, java.util.concurrent.TimeUnit.SECONDS));

        StepVerifier.create(clientWith(Duration.ofMillis(200), 0).score(UUID.randomUUID(), "diff", "java"))
                .assertNext(score -> assertThat(score.degraded()).isTrue())
                .verifyComplete();
    }

    @Test
    @DisplayName("retries never stretch the stage past its latency budget")
    void retriesStayInsideBudget() {
        for (int i = 0; i < 4; i++) {
            server.enqueue(new MockResponse()
                    .setHeader("Content-Type", "application/json")
                    .setBody("{\"pr_id\":\"x\",\"bug_risk_score\":0.5,\"complexity_score\":0.5,\"issues\":[]}")
                    .setBodyDelay(2, java.util.concurrent.TimeUnit.SECONDS));
        }

        Duration elapsed = StepVerifier.create(
                        clientWith(Duration.ofMillis(300), 3).score(UUID.randomUUID(), "diff", "java"))
                .assertNext(score -> assertThat(score.degraded()).isTrue())
                .verifyComplete();

        assertThat(elapsed).isLessThan(Duration.ofMillis(900));
    }

    @Test
    @DisplayName("retries a dropped connection, which arrives wrapped rather than as an IOException")
    void retriesDroppedConnection() {
        server.enqueue(new MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START));
        server.enqueue(new MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody("{\"pr_id\":\"x\",\"bug_risk_score\":0.4,\"complexity_score\":0.2,\"issues\":[]}"));

        StepVerifier.create(clientWith(Duration.ofSeconds(5), 1).score(UUID.randomUUID(), "diff", "java"))
                .assertNext(score -> {
                    assertThat(score.degraded()).isFalse();
                    assertThat(score.bugRiskScore()).isEqualTo(0.4);
                })
                .verifyComplete();

        assertThat(server.getRequestCount()).isEqualTo(2);
    }
}
