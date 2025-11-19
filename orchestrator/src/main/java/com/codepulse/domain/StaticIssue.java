package com.codepulse.domain;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * A single finding attributed to one analysis tool.
 *
 * <p>PMD, Checkstyle and the ML scorer all normalise into this shape so the
 * dashboard can render one unified issue list.
 *
 * @param tool     producing tool, e.g. {@code pmd}, {@code checkstyle}, {@code codebert}
 * @param rule     rule or check identifier
 * @param severity one of {@code info}, {@code warning}, {@code error}
 * @param file     path relative to the repository root
 * @param line     1-based line number, or 0 when the finding is file-scoped
 * @param message  human-readable description
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record StaticIssue(
        String tool,
        String rule,
        String severity,
        String file,
        int line,
        String message) {

    public static final String SEVERITY_INFO = "info";
    public static final String SEVERITY_WARNING = "warning";
    public static final String SEVERITY_ERROR = "error";

    /**
     * Normalises the numeric priority scales used by PMD (1 = highest) and
     * Checkstyle onto the three severities the dashboard understands.
     */
    public static String severityFromPriority(int priority) {
        if (priority <= 2) {
            return SEVERITY_ERROR;
        }
        if (priority == 3) {
            return SEVERITY_WARNING;
        }
        return SEVERITY_INFO;
    }
}
