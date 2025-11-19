package com.codepulse.domain;

import java.time.Instant;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import org.hibernate.annotations.CreationTimestamp;

/** A pull-request delivery accepted from the gateway. */
@Entity
@Table(name = "pr_events")
public class PrEvent {

    @Id
    @GeneratedValue
    @Column(name = "id", updatable = false, nullable = false)
    private UUID id;

    @Column(name = "github_pr_id", nullable = false)
    private long githubPrId;

    @Column(name = "repo", nullable = false)
    private String repo;

    @Column(name = "diff_text", nullable = false)
    private String diffText;

    @CreationTimestamp
    @Column(name = "received_at", updatable = false)
    private Instant receivedAt;

    protected PrEvent() {
        // Required by JPA.
    }

    public PrEvent(long githubPrId, String repo, String diffText) {
        this.githubPrId = githubPrId;
        this.repo = repo;
        this.diffText = diffText;
    }

    public UUID getId() {
        return id;
    }

    public long getGithubPrId() {
        return githubPrId;
    }

    public String getRepo() {
        return repo;
    }

    public String getDiffText() {
        return diffText;
    }

    public Instant getReceivedAt() {
        return receivedAt;
    }
}
