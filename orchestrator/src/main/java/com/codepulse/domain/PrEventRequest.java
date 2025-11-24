package com.codepulse.domain;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

/**
 * Normalised pull-request delivery accepted at {@code POST /api/pr-events}.
 *
 * <p>The gateway has already verified the GitHub signature and reduced the raw
 * webhook to this shape.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record PrEventRequest(
        @JsonAlias("github_pr_id")
        @Positive(message = "github_pr_id must be positive")
        long githubPrId,

        @NotBlank(message = "repo is required")
        @Size(max = 512, message = "repo is implausibly long")
        String repo,

        @JsonAlias("diff_text")
        @NotBlank(message = "diff_text is required")
        String diffText,

        String language) {

    public PrEventRequest {
        language = (language == null || language.isBlank()) ? "unknown" : language.toLowerCase();
    }
}
