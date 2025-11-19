package com.codepulse.db;

import com.codepulse.domain.AnalysisResult;

/** Repository operations that Spring Data cannot derive. */
public interface AnalysisRepositoryCustom {

    /**
     * Inserts or updates the analysis row for a pull-request event.
     *
     * <p>A plain {@code save} is not sufficient. The ML service writes the
     * {@code embedding} column for the same {@code pr_event_id} from its own
     * process, and {@code analysis_results_pr_event_id_key} makes the second
     * writer's insert fail. Both sides therefore upsert and touch disjoint
     * columns, which makes the two writes commutative.
     *
     * @return the persisted row, including generated id and timestamp
     */
    AnalysisResult upsert(AnalysisResult result);
}
