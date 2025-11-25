package com.codepulse.pipeline;

import java.nio.file.Path;
import java.util.List;

import com.codepulse.TestProperties;
import com.codepulse.domain.StaticAnalysisReport;
import com.codepulse.domain.StaticIssue;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import reactor.test.StepVerifier;

import static org.assertj.core.api.Assertions.assertThat;

class StaticAnalyzerTest {

    private final StaticAnalyzer analyzer = new StaticAnalyzer(TestProperties.defaults());
    private final Path sandbox = Path.of("/tmp/codepulse/pr-1");

    @Test
    @DisplayName("maps a PMD report onto the unified issue model")
    void parsesPmdReport() {
        String xml = """
                <?xml version="1.0" encoding="UTF-8"?>
                <pmd version="7.0.0">
                  <file name="/tmp/codepulse/pr-1/src/Main.java">
                    <violation beginline="12" endline="12" rule="UnusedPrivateField"
                               ruleset="Best Practices" priority="3">
                      Avoid unused private fields such as 'cache'.
                    </violation>
                    <violation beginline="30" endline="31" rule="EmptyCatchBlock"
                               ruleset="Error Prone" priority="1">
                      Avoid empty catch blocks
                    </violation>
                  </file>
                </pmd>
                """;

        List<StaticIssue> issues = analyzer.parsePmdReport(xml, sandbox);

        assertThat(issues).hasSize(2);
        assertThat(issues.get(0).tool()).isEqualTo("pmd");
        assertThat(issues.get(0).rule()).isEqualTo("UnusedPrivateField");
        assertThat(issues.get(0).severity()).isEqualTo(StaticIssue.SEVERITY_WARNING);
        assertThat(issues.get(0).file()).isEqualTo("src/Main.java");
        assertThat(issues.get(0).line()).isEqualTo(12);
        assertThat(issues.get(0).message()).isEqualTo("Avoid unused private fields such as 'cache'.");
        assertThat(issues.get(1).severity()).isEqualTo(StaticIssue.SEVERITY_ERROR);
    }

    @Test
    @DisplayName("maps a Checkstyle report onto the unified issue model")
    void parsesCheckstyleReport() {
        String xml = """
                <?xml version="1.0" encoding="UTF-8"?>
                <checkstyle version="10.15.0">
                  <file name="/tmp/codepulse/pr-1/src/Main.java">
                    <error line="7" column="1" severity="warning"
                           message="Missing a Javadoc comment."
                           source="com.puppycrawl.tools.checkstyle.checks.javadoc.JavadocTypeCheck"/>
                    <error line="19" severity="error"
                           message="'if' construct must use '{}'s."
                           source="com.puppycrawl.tools.checkstyle.checks.blocks.NeedBracesCheck"/>
                  </file>
                </checkstyle>
                """;

        List<StaticIssue> issues = analyzer.parseCheckstyleReport(xml, sandbox);

        assertThat(issues).hasSize(2);
        assertThat(issues.get(0).tool()).isEqualTo("checkstyle");
        assertThat(issues.get(0).rule()).isEqualTo("JavadocType");
        assertThat(issues.get(0).severity()).isEqualTo(StaticIssue.SEVERITY_WARNING);
        assertThat(issues.get(1).rule()).isEqualTo("NeedBraces");
        assertThat(issues.get(1).severity()).isEqualTo(StaticIssue.SEVERITY_ERROR);
        assertThat(issues.get(1).line()).isEqualTo(19);
    }

    @Test
    @DisplayName("malformed analyser output yields no issues rather than throwing")
    void toleratesMalformedReports() {
        assertThat(analyzer.parsePmdReport("<pmd", sandbox)).isEmpty();
        assertThat(analyzer.parseCheckstyleReport("not xml at all", sandbox)).isEmpty();
    }

    @Test
    @DisplayName("rejects XML that tries to pull in an external entity")
    void rejectsExternalEntities() {
        String xxe = """
                <?xml version="1.0"?>
                <!DOCTYPE pmd [<!ENTITY xxe SYSTEM "file:///etc/passwd">]>
                <pmd><file name="a.java"><violation beginline="1" rule="R" priority="1">&xxe;</violation></file></pmd>
                """;

        assertThat(analyzer.parsePmdReport(xxe, sandbox)).isEmpty();
    }

    @ParameterizedTest
    @CsvSource({
        "1, error",
        "2, error",
        "3, warning",
        "4, info",
        "5, info",
    })
    @DisplayName("PMD priorities collapse onto three severities")
    void mapsPmdPriorities(int priority, String expected) {
        assertThat(StaticIssue.severityFromPriority(priority)).isEqualTo(expected);
    }

    @ParameterizedTest
    @CsvSource({
        "com.puppycrawl.tools.checkstyle.checks.NeedBracesCheck, NeedBraces",
        "com.puppycrawl.tools.checkstyle.checks.FinalClass, FinalClass",
        "'', checkstyle",
    })
    @DisplayName("derives a readable rule name from the Checkstyle source attribute")
    void derivesRuleName(String source, String expected) {
        assertThat(StaticAnalyzer.ruleFromSource(source)).isEqualTo(expected);
    }

    @Test
    @DisplayName("reports degraded when the analyser binaries are absent")
    void degradesWhenToolsMissing() {
        String diff = """
                --- a/Main.java
                +++ b/Main.java
                @@ -0,0 +1,1 @@
                +class Main {}
                """;

        StepVerifier.create(analyzer.analyze(diff, "java"))
                .assertNext(report -> {
                    assertThat(report.degraded()).isTrue();
                    assertThat(report.issues()).isEmpty();
                })
                .verifyComplete();
    }

    @Test
    @DisplayName("an empty diff short-circuits without touching the filesystem")
    void emptyDiffProducesEmptyReport() {
        StepVerifier.create(analyzer.analyze("", "java"))
                .expectNext(StaticAnalysisReport.empty())
                .verifyComplete();
    }
}
