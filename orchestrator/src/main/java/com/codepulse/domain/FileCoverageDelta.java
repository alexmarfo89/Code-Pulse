package com.codepulse.domain;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * Per-file coverage change, used to shade the dashboard heatmap.
 *
 * @param path               source file path as reported by JaCoCo
 * @param lineCoverageBefore line ratio in the baseline report
 * @param lineCoverageAfter  line ratio in the head report
 * @param lineCoverageDelta  after minus before
 * @param coveredLinesDelta  change in absolute covered lines
 * @param missedLinesDelta   change in absolute missed lines
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record FileCoverageDelta(
        String path,
        double lineCoverageBefore,
        double lineCoverageAfter,
        double lineCoverageDelta,
        int coveredLinesDelta,
        int missedLinesDelta) {
}
