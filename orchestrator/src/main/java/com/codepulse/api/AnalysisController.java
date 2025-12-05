package com.codepulse.api;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

import com.codepulse.db.AnalysisRepository;
import com.codepulse.db.PrEventRepository;
import com.codepulse.domain.AnalysisDetail;
import com.codepulse.domain.AnalysisResult;
import com.codepulse.domain.AnalysisSummary;
import com.codepulse.domain.PrEvent;
import com.codepulse.domain.TrendPoint;

import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/** Read API over stored analyses. */
@RestController
@RequestMapping("/api/analysis")
public class AnalysisController {

    /** Sample window for the dashboard's aggregate risk figure. */
    private static final int RISK_SAMPLE_SIZE = 100;

    private static final int MAX_PAGE_SIZE = 200;

    private final AnalysisRepository analysisRepository;
    private final PrEventRepository prEventRepository;

    public AnalysisController(AnalysisRepository analysisRepository, PrEventRepository prEventRepository) {
        this.analysisRepository = analysisRepository;
        this.prEventRepository = prEventRepository;
    }

    /**
     * Fetches one analysis.
     *
     * <p>{@code prId} accepts either the internal pull-request event UUID or
     * the GitHub pull-request id, because the dashboard links from both.
     */
    @GetMapping(value = "/{prId}", produces = MediaType.APPLICATION_JSON_VALUE)
    public Mono<AnalysisDetail> byPullRequest(@PathVariable String prId) {
        return blocking(() -> resolve(prId)
                .orElseThrow(() -> new ResponseStatusException(
                        HttpStatus.NOT_FOUND, "no analysis for pull request " + prId)));
    }

    /** Recent analyses, newest first. */
    @GetMapping(produces = MediaType.APPLICATION_JSON_VALUE)
    public Mono<List<AnalysisSummary>> recent(@RequestParam(defaultValue = "50") int limit) {
        int capped = Math.clamp(limit, 1, MAX_PAGE_SIZE);
        return blocking(() -> analysisRepository.findRecent(PageRequest.of(0, capped)));
    }

    /** Aggregate figures for the dashboard header. */
    @GetMapping(value = "/stats", produces = MediaType.APPLICATION_JSON_VALUE)
    public Mono<Map<String, Object>> stats() {
        return blocking(() -> Map.of(
                "analysed_total", analysisRepository.count(),
                "average_bug_risk", analysisRepository.averageBugRisk(RISK_SAMPLE_SIZE),
                "average_coverage_delta", analysisRepository.averageCoverageDelta(RISK_SAMPLE_SIZE),
                "sample_size", RISK_SAMPLE_SIZE));
    }

    /** Risk and coverage series for the dashboard trend chart, oldest first. */
    @GetMapping(value = "/trend", produces = MediaType.APPLICATION_JSON_VALUE)
    public Mono<List<TrendPoint>> trend(@RequestParam(defaultValue = "50") int limit) {
        int capped = Math.clamp(limit, 1, MAX_PAGE_SIZE);
        return blocking(() -> {
            List<TrendPoint> points = analysisRepository.recentTrend(capped).stream()
                    .map(AnalysisController::toTrendPoint)
                    .collect(Collectors.toCollection(ArrayList::new));
            // The query returns newest first for the LIMIT; charts read left
            // to right in time order.
            Collections.reverse(points);
            return List.copyOf(points);
        });
    }

    private static TrendPoint toTrendPoint(Object[] row) {
        double risk = ((Number) row[1]).doubleValue();
        Double coverage = row[2] == null ? null : ((Number) row[2]).doubleValue();
        return new TrendPoint(toInstant(row[0]), risk, coverage);
    }

    /**
     * Normalises the driver's timestamp type.
     *
     * <p>Which of these a native query yields for a {@code timestamptz} depends
     * on the Hibernate and driver versions, so all three are handled rather
     * than betting on one.
     */
    private static Instant toInstant(Object value) {
        if (value instanceof Instant instant) {
            return instant;
        }
        if (value instanceof OffsetDateTime offset) {
            return offset.toInstant();
        }
        if (value instanceof Timestamp timestamp) {
            return timestamp.toInstant();
        }
        throw new IllegalStateException("unsupported timestamp type " + value.getClass());
    }

    private Optional<AnalysisDetail> resolve(String prId) {
        Optional<AnalysisResult> result = asUuid(prId)
                .flatMap(analysisRepository::findByPrEventId)
                .or(() -> asLong(prId)
                        .flatMap(githubId -> analysisRepository
                                .findByGithubPrId(githubId, PageRequest.of(0, 1))
                                .stream()
                                .findFirst()));

        return result.map(analysis -> {
            PrEvent event = prEventRepository.findById(analysis.getPrEventId()).orElse(null);
            return AnalysisDetail.from(analysis, event);
        });
    }

    /**
     * JPA is blocking, so every repository call is offloaded rather than run
     * on a Netty event-loop thread.
     */
    private static <T> Mono<T> blocking(java.util.concurrent.Callable<T> work) {
        return Mono.fromCallable(work).subscribeOn(Schedulers.boundedElastic());
    }

    private static Optional<UUID> asUuid(String value) {
        try {
            return Optional.of(UUID.fromString(value));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    private static Optional<Long> asLong(String value) {
        try {
            return Optional.of(Long.parseLong(value));
        } catch (NumberFormatException e) {
            return Optional.empty();
        }
    }
}
