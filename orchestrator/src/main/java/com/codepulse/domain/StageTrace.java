package com.codepulse.domain;

/**
 * Outcome of one pipeline stage, surfaced in the dashboard's trace panel.
 *
 * @param stage      {@code ml}, {@code static} or {@code coverage}
 * @param status     {@code ok}, {@code degraded}, {@code failed} or {@code skipped}
 * @param durationMs wall-clock time the stage took
 * @param detail     short human-readable summary
 */
public record StageTrace(String stage, String status, long durationMs, String detail) {

    public static final String STATUS_OK = "ok";
    public static final String STATUS_DEGRADED = "degraded";
    public static final String STATUS_FAILED = "failed";
    /** Switched off by configuration: neither a success nor a fault. */
    public static final String STATUS_SKIPPED = "skipped";

    public static StageTrace skipped(String stage, String detail) {
        return new StageTrace(stage, STATUS_SKIPPED, 0L, detail);
    }

    public static StageTrace ok(String stage, long durationMs, String detail) {
        return new StageTrace(stage, STATUS_OK, durationMs, detail);
    }

    public static StageTrace degraded(String stage, long durationMs, String detail) {
        return new StageTrace(stage, STATUS_DEGRADED, durationMs, detail);
    }
}
