package com.codepulse.db;

import java.util.Optional;
import java.util.UUID;

import com.codepulse.domain.PrEvent;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

/** Persistence for accepted pull-request deliveries. */
@Repository
public interface PrEventRepository extends JpaRepository<PrEvent, UUID> {

    /**
     * Most recent delivery for a GitHub pull request. A PR that is pushed to
     * repeatedly produces one row per push, and the newest is the one the
     * dashboard should resolve to.
     */
    Optional<PrEvent> findFirstByGithubPrIdOrderByReceivedAtDesc(long githubPrId);
}
