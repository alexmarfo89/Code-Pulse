package com.codepulse.domain;

/**
 * Absolute counter totals parsed from a single JaCoCo XML report.
 *
 * @param coveredLines    LINE counter, covered attribute
 * @param missedLines     LINE counter, missed attribute
 * @param coveredBranches BRANCH counter, covered attribute
 * @param missedBranches  BRANCH counter, missed attribute
 */
public record CoverageSummary(
        int coveredLines,
        int missedLines,
        int coveredBranches,
        int missedBranches) {

    public static final CoverageSummary EMPTY = new CoverageSummary(0, 0, 0, 0);

    /** Covered lines as a fraction of all instrumented lines. */
    public double lineRatio() {
        return ratio(coveredLines, missedLines);
    }

    /** Covered branches as a fraction of all instrumented branches. */
    public double branchRatio() {
        return ratio(coveredBranches, missedBranches);
    }

    private static double ratio(int covered, int missed) {
        int total = covered + missed;
        // A module with no branches at all is fully covered by definition;
        // reporting 0% would show a phantom regression on every PR.
        return total == 0 ? 0.0 : (double) covered / total;
    }
}
