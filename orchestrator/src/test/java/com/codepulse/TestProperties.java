package com.codepulse;

import java.time.Duration;

import com.codepulse.config.CodePulseProperties;

/** Builders for {@link CodePulseProperties} instances used across tests. */
public final class TestProperties {

    private TestProperties() {
    }

    public static CodePulseProperties defaults() {
        return new CodePulseProperties(
                new CodePulseProperties.Jwt("test-secret-that-is-at-least-32-bytes", "codepulse-gateway"),
                new CodePulseProperties.Ml(true, "http://localhost:1", Duration.ofMillis(500), 1),
                new CodePulseProperties.StaticAnalysis(
                        true, Duration.ofSeconds(2),
                        "/nonexistent/pmd", "/nonexistent/checkstyle.jar", "/nonexistent/checks.xml",
                        System.getProperty("java.io.tmpdir") + "/codepulse-test"),
                new CodePulseProperties.Coverage(true, Duration.ofSeconds(2), "/nonexistent/coverage"),
                new CodePulseProperties.Sse(Duration.ofSeconds(15), 64));
    }

    public static CodePulseProperties withMlBaseUrl(String baseUrl, Duration timeout, int maxRetries) {
        CodePulseProperties base = defaults();
        return new CodePulseProperties(
                base.jwt(),
                new CodePulseProperties.Ml(true, baseUrl, timeout, maxRetries),
                base.staticAnalysis(),
                base.coverage(),
                base.sse());
    }

    public static CodePulseProperties withMlDisabled() {
        CodePulseProperties base = defaults();
        CodePulseProperties.Ml ml = base.ml();
        return new CodePulseProperties(
                base.jwt(),
                new CodePulseProperties.Ml(false, ml.baseUrl(), ml.timeout(), ml.maxRetries()),
                base.staticAnalysis(),
                base.coverage(),
                base.sse());
    }

    public static CodePulseProperties withCoverageDir(String reportsDir) {
        CodePulseProperties base = defaults();
        return new CodePulseProperties(
                base.jwt(),
                base.ml(),
                base.staticAnalysis(),
                new CodePulseProperties.Coverage(true, Duration.ofSeconds(2), reportsDir),
                base.sse());
    }
}
