package com.codepulse.domain;

import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.assertThat;

class AnalysisResultTest {

    private static final UUID PR_EVENT_ID = UUID.randomUUID();

    @Test
    @DisplayName("merge concatenates static and model issues")
    void mergeConcatenatesIssues() {
        MlScore ml = new MlScore("x", 0.5, 0.25,
                List.of(new StaticIssue("codebert", "risky", "warning", "A.java", 2, "m")), true, false);
        StaticAnalysisReport statics = new StaticAnalysisReport(
                List.of(new StaticIssue("pmd", "R1", "error", "A.java", 1, "m")), List.of("pmd"), false);

        AnalysisResult result = AnalysisResult.merge(PR_EVENT_ID, ml, statics, CoverageDelta.unavailable());

        assertThat(result.getPrEventId()).isEqualTo(PR_EVENT_ID);
        assertThat(result.getStaticIssues()).extracting(StaticIssue::tool)
                .containsExactly("pmd", "codebert");
        assertThat(result.getBugRiskScore()).isEqualTo(0.5);
        assertThat(result.getComplexityScore()).isEqualTo(0.25);
    }

    @ParameterizedTest
    @CsvSource({
        "1.4, 1.0",
        "-0.2, 0.0",
        "0.63, 0.63",
        "0.0, 0.0",
        "1.0, 1.0",
    })
    @DisplayName("scores outside [0,1] are clamped rather than trusted")
    void clampsScores(double raw, double expected) {
        MlScore ml = new MlScore("x", raw, raw, List.of(), false, false);

        AnalysisResult result = AnalysisResult.merge(
                PR_EVENT_ID, ml, StaticAnalysisReport.empty(), CoverageDelta.unavailable());

        assertThat(result.getBugRiskScore()).isEqualTo(expected);
        assertThat(result.getComplexityScore()).isEqualTo(expected);
    }

    @Test
    @DisplayName("a NaN score collapses to zero instead of poisoning the histogram")
    void handlesNaN() {
        MlScore ml = new MlScore("x", Double.NaN, Double.NaN, List.of(), false, true);

        AnalysisResult result = AnalysisResult.merge(
                PR_EVENT_ID, ml, StaticAnalysisReport.empty(), CoverageDelta.unavailable());

        assertThat(result.getBugRiskScore()).isZero();
    }

    @Test
    @DisplayName("a null coverage delta falls back to unavailable")
    void nullCoverageBecomesUnavailable() {
        AnalysisResult result = AnalysisResult.merge(
                PR_EVENT_ID, MlScore.degraded("x"), StaticAnalysisReport.empty(), null);

        assertThat(result.getCoverageDelta()).isEqualTo(CoverageDelta.unavailable());
        assertThat(result.getCoverageDelta().available()).isFalse();
    }

    @Test
    @DisplayName("reports merge into a single tool list without duplicates")
    void reportsMergeToolLists() {
        StaticAnalysisReport pmd = new StaticAnalysisReport(List.of(), List.of("pmd"), false);
        StaticAnalysisReport checkstyle = new StaticAnalysisReport(List.of(), List.of("pmd", "checkstyle"), true);

        StaticAnalysisReport merged = pmd.merge(checkstyle);

        assertThat(merged.tools()).containsExactly("pmd", "checkstyle");
        assertThat(merged.degraded()).isTrue();
    }
}
