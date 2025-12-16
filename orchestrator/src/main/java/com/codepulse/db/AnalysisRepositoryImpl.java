package com.codepulse.db;

import java.util.UUID;

import com.codepulse.domain.AnalysisResult;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;

import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/** Native upsert implementation for {@link AnalysisRepositoryCustom}. */
@Repository
public class AnalysisRepositoryImpl implements AnalysisRepositoryCustom {

    private static final String UPSERT_SQL = """
            INSERT INTO analysis_results (
                id, pr_event_id, bug_risk_score, complexity_score,
                static_issues, coverage_delta, stage_trace, created_at)
            VALUES (
                gen_random_uuid(), :prEventId, :bugRisk, :complexity,
                CAST(:staticIssues AS jsonb), CAST(:coverageDelta AS jsonb), CAST(:stageTrace AS jsonb), now())
            ON CONFLICT (pr_event_id) DO UPDATE SET
                bug_risk_score   = EXCLUDED.bug_risk_score,
                complexity_score = EXCLUDED.complexity_score,
                static_issues    = EXCLUDED.static_issues,
                coverage_delta   = EXCLUDED.coverage_delta,
                stage_trace      = EXCLUDED.stage_trace
            """;

    @PersistenceContext
    private EntityManager entityManager;

    private final ObjectMapper objectMapper;

    public AnalysisRepositoryImpl(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    @Override
    @Transactional
    public AnalysisResult upsert(AnalysisResult result) {
        UUID prEventId = result.getPrEventId();

        entityManager.createNativeQuery(UPSERT_SQL)
                .setParameter("prEventId", prEventId)
                .setParameter("bugRisk", result.getBugRiskScore())
                .setParameter("complexity", result.getComplexityScore())
                .setParameter("staticIssues", toJson(result.getStaticIssues()))
                .setParameter("coverageDelta", toJson(result.getCoverageDelta()))
                .setParameter("stageTrace", toJson(result.getStages()))
                .executeUpdate();

        // The row was written by native SQL, so any managed copy in the
        // persistence context is stale; clear before re-reading.
        entityManager.flush();
        entityManager.clear();

        return entityManager
                .createQuery("select a from AnalysisResult a where a.prEventId = :prEventId", AnalysisResult.class)
                .setParameter("prEventId", prEventId)
                .getSingleResult();
    }

    private String toJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("failed to serialise analysis payload to JSON", e);
        }
    }
}
