package com.codepulse.domain;

import java.time.Instant;

/**
 * One point on the dashboard trend chart.
 *
 * <p>{@code lineCoverageDelta} is nullable: an analysis whose coverage stage
 * had no JaCoCo report to compare is a gap in the series, not a zero.
 */
public record TrendPoint(Instant at, double bugRiskScore, Double lineCoverageDelta) {
}
