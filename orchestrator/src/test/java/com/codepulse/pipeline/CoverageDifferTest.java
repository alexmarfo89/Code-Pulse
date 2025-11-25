package com.codepulse.pipeline;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

import com.codepulse.TestProperties;
import com.codepulse.domain.CoverageDelta;
import com.codepulse.domain.FileCoverageDelta;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import reactor.test.StepVerifier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

class CoverageDifferTest {

    private static final String BASE_REPORT = """
            <?xml version="1.0" encoding="UTF-8"?>
            <report name="app">
              <package name="com/acme">
                <sourcefile name="Service.java">
                  <counter type="LINE" missed="10" covered="10"/>
                  <counter type="BRANCH" missed="4" covered="4"/>
                </sourcefile>
              </package>
              <counter type="INSTRUCTION" missed="100" covered="100"/>
              <counter type="LINE" missed="10" covered="10"/>
              <counter type="BRANCH" missed="4" covered="4"/>
            </report>
            """;

    private static final String HEAD_REPORT = """
            <?xml version="1.0" encoding="UTF-8"?>
            <report name="app">
              <package name="com/acme">
                <sourcefile name="Service.java">
                  <counter type="LINE" missed="5" covered="15"/>
                  <counter type="BRANCH" missed="2" covered="6"/>
                </sourcefile>
              </package>
              <counter type="INSTRUCTION" missed="50" covered="150"/>
              <counter type="LINE" missed="5" covered="15"/>
              <counter type="BRANCH" missed="2" covered="6"/>
            </report>
            """;

    @Test
    @DisplayName("computes line and branch deltas between two JaCoCo reports")
    void computesDeltas(@TempDir Path tempDir) throws Exception {
        UUID prId = UUID.randomUUID();
        writeReports(tempDir, prId, BASE_REPORT, HEAD_REPORT);

        CoverageDiffer differ = new CoverageDiffer(TestProperties.withCoverageDir(tempDir.toString()));

        StepVerifier.create(differ.diff(prId))
                .assertNext(delta -> {
                    assertThat(delta.available()).isTrue();
                    assertThat(delta.lineCoverageBefore()).isCloseTo(0.50, within(1e-9));
                    assertThat(delta.lineCoverageAfter()).isCloseTo(0.75, within(1e-9));
                    assertThat(delta.lineCoverageDelta()).isCloseTo(0.25, within(1e-9));
                    assertThat(delta.branchCoverageDelta()).isCloseTo(0.25, within(1e-9));
                    assertThat(delta.coveredLinesDelta()).isEqualTo(5);
                    assertThat(delta.missedLinesDelta()).isEqualTo(-5);
                    assertThat(delta.isRegression()).isFalse();
                })
                .verifyComplete();
    }

    @Test
    @DisplayName("surfaces per-file deltas for the heatmap")
    void producesPerFileDeltas(@TempDir Path tempDir) throws Exception {
        UUID prId = UUID.randomUUID();
        writeReports(tempDir, prId, BASE_REPORT, HEAD_REPORT);

        CoverageDiffer differ = new CoverageDiffer(TestProperties.withCoverageDir(tempDir.toString()));

        StepVerifier.create(differ.diff(prId))
                .assertNext(delta -> {
                    assertThat(delta.files()).hasSize(1);
                    FileCoverageDelta file = delta.files().get(0);
                    assertThat(file.path()).isEqualTo("com/acme/Service.java");
                    assertThat(file.lineCoverageDelta()).isCloseTo(0.25, within(1e-9));
                    assertThat(file.coveredLinesDelta()).isEqualTo(5);
                })
                .verifyComplete();
    }

    @Test
    @DisplayName("detects a coverage regression")
    void detectsRegression(@TempDir Path tempDir) throws Exception {
        UUID prId = UUID.randomUUID();
        writeReports(tempDir, prId, HEAD_REPORT, BASE_REPORT);

        CoverageDiffer differ = new CoverageDiffer(TestProperties.withCoverageDir(tempDir.toString()));

        StepVerifier.create(differ.diff(prId))
                .assertNext(delta -> {
                    assertThat(delta.lineCoverageDelta()).isNegative();
                    assertThat(delta.isRegression()).isTrue();
                })
                .verifyComplete();
    }

    @Test
    @DisplayName("reports unavailable rather than a zero delta when reports are missing")
    void missingReportsAreUnavailable(@TempDir Path tempDir) {
        CoverageDiffer differ = new CoverageDiffer(TestProperties.withCoverageDir(tempDir.toString()));

        StepVerifier.create(differ.diff(UUID.randomUUID()))
                .expectNext(CoverageDelta.unavailable())
                .verifyComplete();
    }

    @Test
    @DisplayName("reads report totals from direct children, not every nested counter")
    void doesNotDoubleCountNestedCounters() {
        CoverageDiffer differ = new CoverageDiffer(TestProperties.defaults());

        CoverageDiffer.Report report = differ.parseReport(BASE_REPORT);

        assertThat(report.total().coveredLines()).isEqualTo(10);
        assertThat(report.total().missedLines()).isEqualTo(10);
        assertThat(report.files()).containsOnlyKeys("com/acme/Service.java");
    }

    @Test
    @DisplayName("a module with no branches counts as fully covered, not zero")
    void treatsAbsentCountersAsFullyCovered() {
        CoverageDiffer differ = new CoverageDiffer(TestProperties.defaults());

        CoverageDiffer.Report report = differ.parseReport("""
                <report name="app"><counter type="LINE" missed="0" covered="4"/></report>
                """);

        assertThat(report.total().lineRatio()).isEqualTo(1.0);
        assertThat(report.total().branchRatio()).isEqualTo(0.0);
    }

    private static void writeReports(Path root, UUID prId, String base, String head) throws Exception {
        Path baseDir = root.resolve(prId.toString()).resolve("base");
        Path headDir = root.resolve(prId.toString()).resolve("head");
        Files.createDirectories(baseDir);
        Files.createDirectories(headDir);
        Files.writeString(baseDir.resolve("jacoco.xml"), base);
        Files.writeString(headDir.resolve("jacoco.xml"), head);
    }
}
