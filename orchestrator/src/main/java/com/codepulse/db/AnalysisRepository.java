package com.codepulse.db;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import com.codepulse.domain.AnalysisResult;
import com.codepulse.domain.AnalysisSummary;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

/** Persistence for merged analysis results. */
@Repository
public interface AnalysisRepository extends JpaRepository<AnalysisResult, UUID>, AnalysisRepositoryCustom {

    Optional<AnalysisResult> findByPrEventId(UUID prEventId);

    /** Most recent analysis for a GitHub pull request number. */
    @Query("""
            select a from AnalysisResult a
            join a.prEvent e
            where e.githubPrId = :githubPrId
            order by a.createdAt desc
            """)
    List<AnalysisResult> findByGithubPrId(@Param("githubPrId") long githubPrId, Pageable pageable);

    /** Dashboard list, newest first. */
    @Query("""
            select new com.codepulse.domain.AnalysisSummary(
                a.prEventId, e.githubPrId, e.repo, a.bugRiskScore, a.complexityScore, a.createdAt)
            from AnalysisResult a
            join a.prEvent e
            order by a.createdAt desc
            """)
    List<AnalysisSummary> findRecent(Pageable pageable);

    /**
     * Risk and coverage series for the dashboard trend chart, newest first.
     *
     * <p>Native because the coverage delta lives inside a JSONB column, which
     * JPQL cannot reach. Columns come back as {@code [Instant, Double, Double]}
     * and are mapped by the controller.
     */
    @Query(value = """
            select a.created_at,
                   a.bug_risk_score,
                   case when a.coverage_delta->>'available' = 'true'
                        then (a.coverage_delta->>'lineCoverageDelta')::float
                        else null end as line_coverage_delta
            from analysis_results a
            order by a.created_at desc
            limit :sampleSize
            """, nativeQuery = true)
    List<Object[]> recentTrend(@Param("sampleSize") int sampleSize);

    /** Mean line-coverage delta across recent analyses that reported coverage. */
    @Query(value = """
            select coalesce(avg((coverage_delta->>'lineCoverageDelta')::float), 0)
            from (
                select coverage_delta from analysis_results
                where coverage_delta->>'available' = 'true'
                order by created_at desc
                limit :sampleSize
            ) recent
            """, nativeQuery = true)
    double averageCoverageDelta(@Param("sampleSize") int sampleSize);

    /** Mean bug-risk across the most recent analyses, for the header gauge. */
    @Query(value = """
            select coalesce(avg(bug_risk_score), 0)
            from (
                select bug_risk_score from analysis_results
                order by created_at desc
                limit :sampleSize
            ) recent
            """, nativeQuery = true)
    double averageBugRisk(@Param("sampleSize") int sampleSize);
}
