package com.codepulse.domain;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import jakarta.persistence.Transient;

import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/**
 * Merged output of the three pipeline stages, persisted to
 * {@code analysis_results}.
 *
 * <p>The {@code embedding vector(384)} column is intentionally not mapped
 * here. The ML service owns it and writes it directly through psycopg2, since
 * pgvector has no Hibernate type and round-tripping 384 floats through JPA
 * would buy nothing. Both writers upsert on {@code pr_event_id} and touch
 * disjoint column sets, so they are order-independent.
 */
@Entity
@Table(name = "analysis_results")
public class AnalysisResult {

    @Id
    @GeneratedValue
    @Column(name = "id", updatable = false, nullable = false)
    private UUID id;

    @Column(name = "pr_event_id")
    private UUID prEventId;

    /**
     * Read-only association over the same column, so dashboard queries can
     * join to the originating pull request without a second round trip.
     */
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "pr_event_id", insertable = false, updatable = false)
    private PrEvent prEvent;

    @Column(name = "bug_risk_score", nullable = false)
    private double bugRiskScore;

    @Column(name = "complexity_score", nullable = false)
    private double complexityScore;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "static_issues")
    private List<StaticIssue> staticIssues = new ArrayList<>();

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "coverage_delta")
    private CoverageDelta coverageDelta = CoverageDelta.unavailable();

    @CreationTimestamp
    @Column(name = "created_at", updatable = false)
    private Instant createdAt;

    /**
     * Per-stage timings and outcomes. Not persisted: this is diagnostic
     * telemetry for the live dashboard trace panel, not analysis state.
     */
    @Transient
    private List<StageTrace> stages = new ArrayList<>();

    protected AnalysisResult() {
        // Required by JPA.
    }

    /**
     * Merges the three concurrent pipeline stages into a single result.
     *
     * <p>Every stage is allowed to degrade independently: a merged result is
     * always produced so long as the pull request itself was recorded.
     */
    public static AnalysisResult merge(
            UUID prEventId,
            MlScore mlScore,
            StaticAnalysisReport staticReport,
            CoverageDelta coverage) {

        AnalysisResult result = new AnalysisResult();
        result.prEventId = prEventId;
        result.bugRiskScore = clampUnitInterval(mlScore.bugRiskScore());
        result.complexityScore = clampUnitInterval(mlScore.complexityScore());
        result.coverageDelta = coverage == null ? CoverageDelta.unavailable() : coverage;

        List<StaticIssue> combined = new ArrayList<>(staticReport.issues());
        combined.addAll(mlScore.issues());
        result.staticIssues = combined;

        return result;
    }

    /**
     * Scores outside {@code [0, 1]} would corrupt the risk gauge and the
     * Prometheus distribution, so a misbehaving model is clamped rather than
     * trusted.
     */
    private static double clampUnitInterval(double value) {
        if (Double.isNaN(value)) {
            return 0.0;
        }
        return Math.max(0.0, Math.min(1.0, value));
    }

    public UUID getId() {
        return id;
    }

    public UUID getPrEventId() {
        return prEventId;
    }

    public double getBugRiskScore() {
        return bugRiskScore;
    }

    public double getComplexityScore() {
        return complexityScore;
    }

    public List<StaticIssue> getStaticIssues() {
        return staticIssues == null ? List.of() : List.copyOf(staticIssues);
    }

    public CoverageDelta getCoverageDelta() {
        return coverageDelta;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public List<StageTrace> getStages() {
        return stages == null ? List.of() : List.copyOf(stages);
    }

    public void setStages(List<StageTrace> stages) {
        this.stages = stages == null ? new ArrayList<>() : new ArrayList<>(stages);
    }
}
