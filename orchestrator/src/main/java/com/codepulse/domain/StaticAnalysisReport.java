package com.codepulse.domain;

import java.util.ArrayList;
import java.util.List;

/**
 * Combined output of every static analyser that ran for a pull request.
 *
 * @param issues   findings from all tools, in discovery order
 * @param tools    identifiers of the analysers that produced usable output
 * @param degraded true when at least one analyser failed, timed out or was
 *                 unavailable, so the issue list may be incomplete
 */
public record StaticAnalysisReport(List<StaticIssue> issues, List<String> tools, boolean degraded) {

    public StaticAnalysisReport {
        issues = issues == null ? List.of() : List.copyOf(issues);
        tools = tools == null ? List.of() : List.copyOf(tools);
    }

    /** No analyser produced output. */
    public static StaticAnalysisReport empty() {
        return new StaticAnalysisReport(List.of(), List.of(), false);
    }

    /** No analyser produced output because the stage failed. */
    public static StaticAnalysisReport failed() {
        return new StaticAnalysisReport(List.of(), List.of(), true);
    }

    /** Merges another report into this one. */
    public StaticAnalysisReport merge(StaticAnalysisReport other) {
        List<StaticIssue> combined = new ArrayList<>(issues);
        combined.addAll(other.issues());

        List<String> combinedTools = new ArrayList<>(tools);
        other.tools().stream().filter(t -> !combinedTools.contains(t)).forEach(combinedTools::add);

        return new StaticAnalysisReport(combined, combinedTools, this.degraded || other.degraded());
    }

    /** Count of findings at {@code error} severity. */
    public long errorCount() {
        return issues.stream().filter(i -> StaticIssue.SEVERITY_ERROR.equals(i.severity())).count();
    }
}
