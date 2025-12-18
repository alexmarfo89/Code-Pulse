package com.codepulse.pipeline;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

import com.codepulse.TestProperties;
import com.codepulse.db.AnalysisRepository;
import com.codepulse.db.PrEventRepository;
import com.codepulse.domain.AnalysisFrame;
import com.codepulse.domain.AnalysisResult;
import com.codepulse.domain.CoverageDelta;
import com.codepulse.domain.CoverageSummary;
import com.codepulse.domain.MlScore;
import com.codepulse.domain.PrEvent;
import com.codepulse.domain.PrEventRequest;
import com.codepulse.domain.StageTrace;
import com.codepulse.domain.StaticAnalysisReport;
import com.codepulse.domain.StaticIssue;
import com.codepulse.metrics.PipelineMetrics;
import com.codepulse.ml.MlServiceClient;
import com.codepulse.sse.AnalysisStream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class PipelineOrchestratorTest {

    private static final String DIFF = """
            --- a/Main.java
            +++ b/Main.java
            @@ -0,0 +1,1 @@
            +class Main {}
            """;

    @Mock private MlServiceClient mlClient;
    @Mock private StaticAnalyzer staticAnalyzer;
    @Mock private CoverageDiffer coverageDiffer;
    @Mock private PrEventRepository prEventRepository;
    @Mock private AnalysisRepository analysisRepository;
    @Mock private AnalysisStream analysisStream;
    @Mock private PipelineMetrics metrics;

    private PipelineOrchestrator pipeline;
    private UUID prEventId;

    @BeforeEach
    void setUp() {
        pipeline = new PipelineOrchestrator(mlClient, staticAnalyzer, coverageDiffer,
                prEventRepository, analysisRepository, analysisStream, metrics, TestProperties.defaults());

        prEventId = UUID.randomUUID();
    }

    /**
     * Stubs the happy-path persistence layer. Kept out of {@code setUp} so the
     * failure test can stub {@code save} differently without tripping
     * Mockito's strict-stub checking.
     */
    private void stubPersistence() {
        PrEvent saved = new PrEvent(4242L, "acme/api", DIFF);
        ReflectionTestUtils.setField(saved, "id", prEventId);
        when(prEventRepository.save(any(PrEvent.class))).thenReturn(saved);
        when(analysisRepository.upsert(any(AnalysisResult.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));
    }

    private PrEventRequest request() {
        return new PrEventRequest(4242L, "acme/api", DIFF, "java");
    }

    @Test
    @DisplayName("merges all three stages into one frame")
    void mergesAllStages() {
        stubPersistence();
        when(mlClient.score(any(), anyString(), anyString())).thenReturn(Mono.just(
                new MlScore(prEventId.toString(), 0.72, 0.31,
                        List.of(new StaticIssue("codebert", "risky-change", "warning", "Main.java", 1, "dense edit")),
                        true, false)));
        when(staticAnalyzer.analyze(anyString(), anyString())).thenReturn(Mono.just(
                new StaticAnalysisReport(
                        List.of(new StaticIssue("pmd", "EmptyCatchBlock", "error", "Main.java", 9, "empty catch")),
                        List.of("pmd", "checkstyle"), false)));
        when(coverageDiffer.diff(prEventId)).thenReturn(Mono.just(
                CoverageDelta.between(
                        new CoverageSummary(10, 10, 0, 0),
                        new CoverageSummary(15, 5, 0, 0),
                        List.of())));

        StepVerifier.create(pipeline.process(request()))
                .assertNext(frame -> {
                    assertThat(frame.githubPrId()).isEqualTo(4242L);
                    assertThat(frame.repo()).isEqualTo("acme/api");
                    assertThat(frame.bugRiskScore()).isEqualTo(0.72);
                    assertThat(frame.complexityScore()).isEqualTo(0.31);
                    assertThat(frame.issues()).hasSize(2);
                    assertThat(frame.coverage().available()).isTrue();
                    assertThat(frame.stages()).extracting(StageTrace::stage)
                            .containsExactly("ml", "static", "coverage");
                    assertThat(frame.stages()).allSatisfy(
                            stage -> assertThat(stage.status()).isEqualTo(StageTrace.STATUS_OK));
                })
                .verifyComplete();

        verify(analysisStream).emit(any(AnalysisFrame.class));
    }

    @Test
    @DisplayName("runs the three stages concurrently, not one after another")
    void runsStagesConcurrently() {
        stubPersistence();
        Duration stageDelay = Duration.ofMillis(300);

        when(mlClient.score(any(), anyString(), anyString()))
                .thenReturn(Mono.just(MlScore.degraded("x")).delayElement(stageDelay));
        when(staticAnalyzer.analyze(anyString(), anyString()))
                .thenReturn(Mono.just(StaticAnalysisReport.empty()).delayElement(stageDelay));
        when(coverageDiffer.diff(prEventId))
                .thenReturn(Mono.just(CoverageDelta.unavailable()).delayElement(stageDelay));

        long startedAt = System.nanoTime();
        StepVerifier.create(pipeline.process(request()))
                .expectNextCount(1)
                .verifyComplete();
        Duration elapsed = Duration.ofNanos(System.nanoTime() - startedAt);

        // Sequential execution would take at least 900ms; concurrent execution
        // costs roughly one stage.
        assertThat(elapsed).isLessThan(stageDelay.multipliedBy(2));
    }

    @Test
    @DisplayName("a degraded ML stage still produces a persisted result")
    void degradedMlStageStillProducesResult() {
        stubPersistence();
        when(mlClient.score(any(), anyString(), anyString()))
                .thenReturn(Mono.just(MlScore.degraded(prEventId.toString())));
        when(staticAnalyzer.analyze(anyString(), anyString())).thenReturn(Mono.just(
                new StaticAnalysisReport(
                        List.of(new StaticIssue("pmd", "R", "warning", "Main.java", 3, "m")),
                        List.of("pmd"), false)));
        when(coverageDiffer.diff(prEventId)).thenReturn(Mono.just(CoverageDelta.unavailable()));

        StepVerifier.create(pipeline.process(request()))
                .assertNext(frame -> {
                    assertThat(frame.bugRiskScore()).isZero();
                    assertThat(frame.issues()).hasSize(1);
                    assertThat(frame.stages()).filteredOn(s -> s.stage().equals("ml"))
                            .singleElement()
                            .satisfies(s -> assertThat(s.status()).isEqualTo(StageTrace.STATUS_DEGRADED));
                    assertThat(frame.stages()).filteredOn(s -> s.stage().equals("coverage"))
                            .singleElement()
                            .satisfies(s -> assertThat(s.status()).isEqualTo(StageTrace.STATUS_DEGRADED));
                })
                .verifyComplete();

        verify(analysisRepository).upsert(any(AnalysisResult.class));
    }

    @Test
    @DisplayName("with ML disabled the model is never called and the stage is marked skipped")
    void mlDisabledSkipsModel() {
        pipeline = new PipelineOrchestrator(mlClient, staticAnalyzer, coverageDiffer,
                prEventRepository, analysisRepository, analysisStream, metrics, TestProperties.withMlDisabled());
        stubPersistence();
        when(staticAnalyzer.analyze(anyString(), anyString()))
                .thenReturn(Mono.just(StaticAnalysisReport.empty()));
        when(coverageDiffer.diff(prEventId)).thenReturn(Mono.just(CoverageDelta.unavailable()));

        StepVerifier.create(pipeline.process(request()))
                .assertNext(frame -> {
                    assertThat(frame.bugRiskScore()).isZero();
                    assertThat(frame.stages()).filteredOn(s -> s.stage().equals("ml"))
                            .singleElement()
                            .satisfies(s -> {
                                assertThat(s.status()).isEqualTo(StageTrace.STATUS_SKIPPED);
                                assertThat(s.durationMs()).isZero();
                            });
                })
                .verifyComplete();

        verify(mlClient, never()).score(any(), anyString(), anyString());
    }

    @Test
    @DisplayName("records pipeline metrics for every completed run")
    void recordsMetrics() {
        stubPersistence();
        when(mlClient.score(any(), anyString(), anyString()))
                .thenReturn(Mono.just(new MlScore("x", 0.5, 0.5, List.of(), true, false)));
        when(staticAnalyzer.analyze(anyString(), anyString()))
                .thenReturn(Mono.just(StaticAnalysisReport.empty()));
        when(coverageDiffer.diff(prEventId)).thenReturn(Mono.just(CoverageDelta.unavailable()));

        StepVerifier.create(pipeline.process(request())).expectNextCount(1).verifyComplete();

        ArgumentCaptor<Double> risk = ArgumentCaptor.forClass(Double.class);
        verify(metrics).record(org.mockito.ArgumentMatchers.anyLong(), risk.capture(), any());
        assertThat(risk.getValue()).isEqualTo(0.5);
    }

    @Test
    @DisplayName("a failure recording the pull request aborts before any stage runs")
    void abortsWhenEventCannotBeRecorded() {
        when(prEventRepository.save(any(PrEvent.class)))
                .thenThrow(new IllegalStateException("database unavailable"));

        StepVerifier.create(pipeline.process(request()))
                .expectErrorMessage("database unavailable")
                .verify();

        verify(analysisStream, never()).emit(any());
        verify(analysisRepository, never()).upsert(any());
    }
}
