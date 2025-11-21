package com.codepulse.domain;

import java.util.List;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * Change in test coverage introduced by a pull request.
 *
 * <p>Ratios are fractions in {@code [0, 1]}. When no baseline or head JaCoCo
 * report is available the instance is marked unavailable rather than reported
 * as a zero delta, so the dashboard can distinguish "no change" from
 * "not measured".
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record CoverageDelta(
        boolean available,
        double lineCoverageBefore,
        double lineCoverageAfter,
        double lineCoverageDelta,
        double branchCoverageBefore,
        double branchCoverageAfter,
        double branchCoverageDelta,
        int coveredLinesDelta,
        int missedLinesDelta,
        List<FileCoverageDelta> files) {

    public CoverageDelta {
        files = files == null ? List.of() : List.copyOf(files);
    }

    private static final CoverageDelta UNAVAILABLE =
            new CoverageDelta(false, 0, 0, 0, 0, 0, 0, 0, 0, List.of());

    /** No coverage reports were found for this pull request. */
    public static CoverageDelta unavailable() {
        return UNAVAILABLE;
    }

    /** Builds a delta from the baseline and head coverage summaries. */
    public static CoverageDelta between(
            CoverageSummary before, CoverageSummary after, List<FileCoverageDelta> files) {

        return new CoverageDelta(
                true,
                before.lineRatio(),
                after.lineRatio(),
                after.lineRatio() - before.lineRatio(),
                before.branchRatio(),
                after.branchRatio(),
                after.branchRatio() - before.branchRatio(),
                after.coveredLines() - before.coveredLines(),
                after.missedLines() - before.missedLines(),
                files);
    }

    /** True when the pull request reduces line coverage. */
    public boolean isRegression() {
        return available && lineCoverageDelta < 0;
    }
}
