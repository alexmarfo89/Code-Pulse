package com.codepulse.domain;

import java.util.List;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * Result of the ML scoring leg of the pipeline.
 *
 * <p>Field aliases mirror the snake_case contract exposed by the Python
 * service so the wire format stays idiomatic on both sides.
 *
 * @param prId            pull-request event identifier echoed by the scorer
 * @param bugRiskScore    probability of a defect, {@code [0, 1]}
 * @param complexityScore normalised complexity, {@code [0, 1]}
 * @param issues          model-attributed findings
 * @param embeddingStored whether the 384-dim embedding reached pgvector
 * @param degraded        true when the score is a fallback, not a model output
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record MlScore(
        @JsonAlias("pr_id") String prId,
        @JsonAlias("bug_risk_score") double bugRiskScore,
        @JsonAlias("complexity_score") double complexityScore,
        List<StaticIssue> issues,
        @JsonAlias("embedding_stored") boolean embeddingStored,
        boolean degraded) {

    public MlScore {
        issues = issues == null ? List.of() : List.copyOf(issues);
    }

    /**
     * Neutral score used when the ML service is unavailable.
     *
     * <p>The pipeline must still produce a result: static analysis and
     * coverage remain valuable on their own, and failing the whole request
     * because one of three stages timed out would make the system far less
     * available than the SLO allows. The frame is flagged {@code degraded} so
     * the dashboard can show the score as unavailable rather than as "safe".
     */
    public static MlScore degraded(String prId) {
        return new MlScore(prId, 0.0, 0.0, List.of(), false, true);
    }
}
