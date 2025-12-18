package com.codepulse.pipeline;

import java.util.ArrayList;
import java.util.List;

import com.codepulse.config.CodePulseProperties;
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
import com.codepulse.metrics.PipelineMetrics;
import com.codepulse.ml.MlServiceClient;
import com.codepulse.sse.AnalysisStream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import reactor.util.function.Tuple2;
import reactor.util.function.Tuples;

/**
 * Fans a pull request out across the three analysis stages and merges the
 * results.
 *
 * <p>The stages are independent, so they run concurrently and the pipeline
 * costs roughly the slowest stage rather than their sum — which is what makes
 * the sub-3s end-to-end target reachable. Every stage degrades in isolation:
 * a merged result is always produced once the pull request is recorded.
 *
 * <p>Persistence is Spring Data JPA, which is blocking. Those calls are
 * therefore pushed onto {@link Schedulers#boundedElastic()}; running them
 * inline would block a Netty event-loop thread and stall unrelated requests.
 */
@Service
public class PipelineOrchestrator {

    private static final Logger log = LoggerFactory.getLogger(PipelineOrchestrator.class);

    private static final String STAGE_ML = "ml";
    private static final String STAGE_STATIC = "static";
    private static final String STAGE_COVERAGE = "coverage";

    private final MlServiceClient mlClient;
    private final StaticAnalyzer staticAnalyzer;
    private final CoverageDiffer coverageDiffer;
    private final PrEventRepository prEventRepository;
    private final AnalysisRepository analysisRepository;
    private final AnalysisStream analysisStream;
    private final PipelineMetrics metrics;
    private final boolean mlEnabled;

    public PipelineOrchestrator(
            MlServiceClient mlClient,
            StaticAnalyzer staticAnalyzer,
            CoverageDiffer coverageDiffer,
            PrEventRepository prEventRepository,
            AnalysisRepository analysisRepository,
            AnalysisStream analysisStream,
            PipelineMetrics metrics,
            CodePulseProperties properties) {
        this.mlClient = mlClient;
        this.staticAnalyzer = staticAnalyzer;
        this.coverageDiffer = coverageDiffer;
        this.prEventRepository = prEventRepository;
        this.analysisRepository = analysisRepository;
        this.analysisStream = analysisStream;
        this.metrics = metrics;
        this.mlEnabled = properties.ml().enabled();
        if (!mlEnabled) {
            log.warn("ML stage disabled by configuration; bug-risk scores will be 0");
        }
    }

    /** Records the delivery, analyses it and publishes the resulting frame. */
    public Mono<AnalysisFrame> process(PrEventRequest request) {
        long startedAt = System.nanoTime();

        return recordEvent(request)
                .flatMap(event -> analyse(event, request.language())
                        .flatMap(this::persist)
                        .map(result -> AnalysisFrame.of(event, result, elapsedMs(startedAt))))
                .doOnNext(frame -> {
                    metrics.record(frame.pipelineMs(), frame.bugRiskScore(), frame.stages());
                    analysisStream.emit(frame);
                    log.info("pipeline complete pr={} repo={} bugRisk={} issues={} in {}ms",
                            frame.githubPrId(), frame.repo(),
                            String.format("%.3f", frame.bugRiskScore()),
                            frame.issues().size(), frame.pipelineMs());
                });
    }

    private Mono<PrEvent> recordEvent(PrEventRequest request) {
        return Mono.fromCallable(() -> prEventRepository.save(
                        new PrEvent(request.githubPrId(), request.repo(), request.diffText())))
                .subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * The parallel core: ML scoring, static analysis and coverage differencing
     * all start at once and the merge waits only for the slowest.
     */
    private Mono<AnalysisResult> analyse(PrEvent event, String language) {
        Mono<Tuple2<Long, MlScore>> ml = mlEnabled
                ? mlClient.score(event.getId(), event.getDiffText(), language).elapsed()
                : Mono.just(Tuples.of(0L, MlScore.degraded(event.getId().toString())));

        Mono<Tuple2<Long, StaticAnalysisReport>> statics =
                staticAnalyzer.analyze(event.getDiffText(), language).elapsed();

        Mono<Tuple2<Long, CoverageDelta>> coverage =
                coverageDiffer.diff(event.getId()).elapsed();

        return Mono.zip(ml, statics, coverage)
                .map(stages -> {
                    MlScore mlScore = stages.getT1().getT2();
                    StaticAnalysisReport staticReport = stages.getT2().getT2();
                    CoverageDelta coverageDelta = stages.getT3().getT2();

                    AnalysisResult result = AnalysisResult.merge(
                            event.getId(), mlScore, staticReport, coverageDelta);
                    result.setStages(traces(stages.getT1().getT1(), mlScore,
                            stages.getT2().getT1(), staticReport,
                            stages.getT3().getT1(), coverageDelta));
                    return result;
                });
    }

    private Mono<AnalysisResult> persist(AnalysisResult result) {
        return Mono.fromCallable(() -> analysisRepository.upsert(result))
                .subscribeOn(Schedulers.boundedElastic());
    }

    private List<StageTrace> traces(
            long mlMs, MlScore mlScore,
            long staticMs, StaticAnalysisReport staticReport,
            long coverageMs, CoverageDelta coverage) {

        List<StageTrace> traces = new ArrayList<>(3);

        if (!mlEnabled) {
            traces.add(StageTrace.skipped(STAGE_ML, "disabled by ML_ENABLED=false"));
        } else if (mlScore.degraded()) {
            traces.add(StageTrace.degraded(STAGE_ML, mlMs, "model unavailable, score withheld"));
        } else {
            traces.add(StageTrace.ok(STAGE_ML, mlMs, String.format(
                    "bug risk %.2f, complexity %.2f", mlScore.bugRiskScore(), mlScore.complexityScore())));
        }

        traces.add(staticReport.degraded()
                ? StageTrace.degraded(STAGE_STATIC, staticMs, "one or more analysers failed")
                : StageTrace.ok(STAGE_STATIC, staticMs, String.format(
                        "%d issues from %s", staticReport.issues().size(),
                        staticReport.tools().isEmpty() ? "no analysers" : String.join(", ", staticReport.tools()))));

        traces.add(coverage.available()
                ? StageTrace.ok(STAGE_COVERAGE, coverageMs, String.format(
                        "line coverage %+.2f%%", coverage.lineCoverageDelta() * 100))
                : StageTrace.degraded(STAGE_COVERAGE, coverageMs, "no JaCoCo reports found"));

        return traces;
    }

    private static long elapsedMs(long startedAtNanos) {
        return (System.nanoTime() - startedAtNanos) / 1_000_000L;
    }
}
