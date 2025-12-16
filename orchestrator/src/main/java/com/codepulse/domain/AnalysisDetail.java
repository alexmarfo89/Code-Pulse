package com.codepulse.domain;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** Full stored analysis for one pull request, served by the REST API. */
public record AnalysisDetail(
        UUID prEventId,
        long githubPrId,
        String repo,
        double bugRiskScore,
        double complexityScore,
        List<StaticIssue> issues,
        CoverageDelta coverage,
        List<StageTrace> stages,
        Instant createdAt) {

    public static AnalysisDetail from(AnalysisResult result, PrEvent event) {
        return new AnalysisDetail(
                result.getPrEventId(),
                event == null ? 0L : event.getGithubPrId(),
                event == null ? "unknown" : event.getRepo(),
                result.getBugRiskScore(),
                result.getComplexityScore(),
                result.getStaticIssues(),
                result.getCoverageDelta(),
                result.getStages(),
                result.getCreatedAt());
    }
}
