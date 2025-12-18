package com.codepulse.config;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Strongly typed view of the {@code codepulse.*} configuration tree.
 *
 * <p>Binding configuration once, at startup, means a typo in a duration or a
 * missing secret fails the context rather than surfacing as a runtime error on
 * the first pull request.
 */
@ConfigurationProperties(prefix = "codepulse")
public record CodePulseProperties(
        Jwt jwt,
        Ml ml,
        StaticAnalysis staticAnalysis,
        Coverage coverage,
        Sse sse) {

    /** JWT verification settings, shared with the Go gateway that mints tokens. */
    public record Jwt(String secret, @DefaultValue("codepulse-gateway") String issuer) {
    }

    /**
     * @param enabled    when false the ML stage is skipped outright, which is
     *                   how the bench measures the pipeline without the model
     * @param baseUrl    root URL of the Python ML service
     * @param timeout    per-attempt budget for a scoring call
     * @param maxRetries retries for transient failures only
     */
    public record Ml(
            @DefaultValue("true") boolean enabled,
            @DefaultValue("http://ml-service:8000") String baseUrl,
            @DefaultValue("2500ms") Duration timeout,
            @DefaultValue("1") int maxRetries) {
    }

    /**
     * @param enabled          master switch for the static analysis stage
     * @param timeout          wall-clock budget for both analysers combined
     * @param pmdBinary        path to the PMD 7 launcher
     * @param checkstyleJar    path to the Checkstyle 10 all-in-one jar
     * @param checkstyleConfig Checkstyle ruleset applied to analysed diffs
     * @param workdir          scratch directory for reconstructed sources
     */
    public record StaticAnalysis(
            @DefaultValue("true") boolean enabled,
            @DefaultValue("2500ms") Duration timeout,
            @DefaultValue("/opt/pmd/bin/pmd") String pmdBinary,
            @DefaultValue("/opt/checkstyle/checkstyle-all.jar") String checkstyleJar,
            @DefaultValue("/opt/checkstyle/pr-checks.xml") String checkstyleConfig,
            @DefaultValue("${java.io.tmpdir}/codepulse-static") String workdir) {
    }

    /**
     * @param reportsDir root holding {@code <prId>/base|head/jacoco.xml}
     */
    public record Coverage(
            @DefaultValue("true") boolean enabled,
            @DefaultValue("1500ms") Duration timeout,
            @DefaultValue("/var/lib/codepulse/coverage") String reportsDir) {
    }

    /**
     * @param heartbeat  comment frame interval that keeps proxies from idling
     *                   the stream out
     * @param bufferSize frames buffered per subscriber before the slowest is
     *                   dropped
     */
    public record Sse(
            @DefaultValue("15s") Duration heartbeat,
            @DefaultValue("256") int bufferSize) {
    }
}
