package com.codepulse.domain;

import java.time.Instant;
import java.util.UUID;

/**
 * Compact per-PR row for the dashboard list.
 *
 * <p>Projected directly in the query so listing recent analyses never loads
 * the full issue and coverage JSON payloads.
 */
public record AnalysisSummary(
        UUID prEventId,
        long githubPrId,
        String repo,
        double bugRiskScore,
        double complexityScore,
        Instant createdAt) {
}
