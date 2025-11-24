package com.codepulse.domain;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * The unit pushed to dashboards over SSE and re-broadcast by the gateway.
 *
 * <p>Deliberately self-contained: a client that connects mid-stream can render
 * a complete card from one frame without issuing follow-up requests.
 */
public record AnalysisFrame(
        UUID prEventId,
        long githubPrId,
        String repo,
        double bugRiskScore,
        double complexityScore,
        List<StaticIssue> issues,
        CoverageDelta coverage,
        List<StageTrace> stages,
        long pipelineMs,
        Instant createdAt) {

    public static AnalysisFrame of(PrEvent event, AnalysisResult result, long pipelineMs) {
        return new AnalysisFrame(
                result.getPrEventId(),
                event.getGithubPrId(),
                event.getRepo(),
                result.getBugRiskScore(),
                result.getComplexityScore(),
                result.getStaticIssues(),
                result.getCoverageDelta(),
                result.getStages(),
                pipelineMs,
                result.getCreatedAt() == null ? Instant.now() : result.getCreatedAt());
    }
}
