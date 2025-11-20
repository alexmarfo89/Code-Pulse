package com.codepulse.ml;

import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * Request body for {@code POST /score} on the ML service.
 *
 * @param prId     pull-request event id, used as the pgvector upsert key
 * @param diffText unified diff to score
 * @param language dominant language of the diff
 */
public record ScoreRequest(
        @JsonProperty("pr_id") String prId,
        @JsonProperty("diff_text") String diffText,
        @JsonProperty("language") String language) {
}
