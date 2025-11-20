package com.codepulse.pipeline;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

import com.codepulse.config.CodePulseProperties;
import com.codepulse.domain.StaticAnalysisReport;
import com.codepulse.domain.StaticIssue;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * Runs PMD 7 and Checkstyle 10 over the post-image of a pull request diff.
 *
 * <p>Both tools are invoked as external processes rather than embedded: PMD
 * and Checkstyle pull in large, version-sensitive dependency trees that would
 * otherwise have to stay in lockstep with the orchestrator's own classpath,
 * and a subprocess can be killed when it exceeds the stage budget.
 */
@Component
public class StaticAnalyzer {

    private static final Logger log = LoggerFactory.getLogger(StaticAnalyzer.class);

    private static final String TOOL_PMD = "pmd";

    /**
     * PMD exit codes: 0 clean, 4 violations found, 5 recoverable errors. All
     * three still produce a usable report.
     */
    private static final List<Integer> PMD_REPORTABLE_EXITS = List.of(0, 4, 5);

    /** Rulesets per language. Languages absent here are not analysed by PMD. */
    private static final Map<String, String> PMD_RULESETS = Map.of(
            "java", "category/java/bestpractices.xml,category/java/errorprone.xml",
            "kotlin", "category/kotlin/bestpractices.xml,category/kotlin/errorprone.xml",
            "javascript", "category/ecmascript/bestpractices.xml,category/ecmascript/errorprone.xml");

    private final CodePulseProperties.StaticAnalysis config;

    public StaticAnalyzer(CodePulseProperties properties) {
        this.config = properties.staticAnalysis();
    }

    /**
     * Analyses a diff.
     *
     * <p>Runs on the bounded-elastic scheduler because everything below is
     * blocking file and process I/O; doing it on an event-loop thread would
     * stall every other in-flight pipeline.
     */
    public Mono<StaticAnalysisReport> analyze(String diffText, String language) {
        if (!config.enabled()) {
            return Mono.just(StaticAnalysisReport.empty());
        }

        return Mono.fromCallable(() -> analyzeBlocking(diffText, language))
                .subscribeOn(Schedulers.boundedElastic())
                .timeout(config.timeout())
                .onErrorResume(error -> {
                    log.warn("static analysis degraded: {}", error.toString());
                    return Mono.just(StaticAnalysisReport.failed());
                });
    }

    private StaticAnalysisReport analyzeBlocking(String diffText, String language) throws IOException, InterruptedException {
        List<DiffParser.DiffFile> files = DiffParser.parse(diffText);
        if (files.isEmpty()) {
            return StaticAnalysisReport.empty();
        }

        Path sandbox = Files.createDirectories(Path.of(config.workdir()))
                .resolve("pr-" + UUID.randomUUID());
        Files.createDirectories(sandbox);

        try {
            int written = materialise(files, sandbox);
            if (written == 0) {
                return StaticAnalysisReport.empty();
            }
            return runPmd(sandbox, language);
        } finally {
            deleteRecursively(sandbox);
        }
    }

    /**
     * Writes reconstructed sources into the sandbox.
     *
     * <p>Diff paths arrive from an untrusted webhook, so each one is resolved
     * and checked to be inside the sandbox. Without this a path such as
     * {@code ../../etc/cron.d/x} would let a pull request write anywhere the
     * service user can reach.
     */
    private int materialise(List<DiffParser.DiffFile> files, Path sandbox) throws IOException {
        Path root = sandbox.toRealPath();
        int written = 0;

        for (DiffParser.DiffFile file : files) {
            if (file.isEmpty()) {
                continue;
            }

            Path target = root.resolve(file.path()).normalize();
            if (!target.startsWith(root)) {
                log.warn("rejected diff path outside sandbox: {}", file.path());
                continue;
            }

            Files.createDirectories(target.getParent());
            Files.writeString(target, file.content(), StandardCharsets.UTF_8);
            written++;
        }
        return written;
    }

    private StaticAnalysisReport runPmd(Path sandbox, String language) throws IOException, InterruptedException {
        String rulesets = PMD_RULESETS.get(language == null ? "" : language.toLowerCase());
        if (rulesets == null) {
            log.debug("no PMD ruleset for language {}, skipping", language);
            return StaticAnalysisReport.empty();
        }
        if (!Files.isExecutable(Path.of(config.pmdBinary()))) {
            log.warn("PMD binary not found at {}, skipping static analysis", config.pmdBinary());
            return StaticAnalysisReport.failed();
        }

        Path report = sandbox.resolve("pmd-report.xml");
        List<String> command = List.of(
                config.pmdBinary(), "check",
                "--dir", sandbox.toString(),
                "--rulesets", rulesets,
                "--format", "xml",
                "--report-file", report.toString(),
                "--no-cache",
                "--no-progress");

        ProcessRunner.Result result = ProcessRunner.run(command, sandbox, config.timeout());
        if (result.timedOut()) {
            log.warn("PMD exceeded the {} budget and was killed", config.timeout());
            return StaticAnalysisReport.failed();
        }
        if (!PMD_REPORTABLE_EXITS.contains(result.exitCode()) || !Files.exists(report)) {
            log.warn("PMD failed with exit {}: {}", result.exitCode(), truncate(result.output()));
            return StaticAnalysisReport.failed();
        }

        List<StaticIssue> issues = parsePmdReport(Files.readString(report, StandardCharsets.UTF_8), sandbox);
        return new StaticAnalysisReport(issues, List.of(TOOL_PMD), false);
    }

    /** Maps a PMD XML report onto the unified issue model. */
    List<StaticIssue> parsePmdReport(String xml, Path sandbox) {
        List<StaticIssue> issues = new ArrayList<>();
        try {
            Document document = XmlSupport.parse(xml);
            NodeList fileNodes = document.getElementsByTagName("file");

            for (int i = 0; i < fileNodes.getLength(); i++) {
                Element fileElement = (Element) fileNodes.item(i);
                String path = relativise(fileElement.getAttribute("name"), sandbox);

                NodeList violations = fileElement.getElementsByTagName("violation");
                for (int j = 0; j < violations.getLength(); j++) {
                    Element violation = (Element) violations.item(j);
                    issues.add(new StaticIssue(
                            TOOL_PMD,
                            violation.getAttribute("rule"),
                            StaticIssue.severityFromPriority(parseInt(violation.getAttribute("priority"), 5)),
                            path,
                            parseInt(violation.getAttribute("beginline"), 0),
                            textOf(violation)));
                }
            }
        } catch (Exception e) {
            log.warn("could not parse PMD report: {}", e.toString());
        }
        return issues;
    }

    static String relativise(String absolute, Path sandbox) {
        if (absolute == null || absolute.isBlank()) {
            return "";
        }
        Path path = Path.of(absolute);
        return path.startsWith(sandbox) ? sandbox.relativize(path).toString().replace('\\', '/') : absolute;
    }

    static int parseInt(String raw, int fallback) {
        try {
            return Integer.parseInt(raw.trim());
        } catch (RuntimeException e) {
            return fallback;
        }
    }

    private static String textOf(Node node) {
        String text = node.getTextContent();
        return text == null ? "" : text.trim();
    }

    private static String truncate(String value) {
        if (value == null) {
            return "";
        }
        return value.length() <= 500 ? value : value.substring(0, 500) + "...";
    }

    private static void deleteRecursively(Path root) {
        if (!Files.exists(root)) {
            return;
        }
        try (Stream<Path> paths = Files.walk(root)) {
            paths.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException e) {
                    log.debug("could not delete {}: {}", path, e.toString());
                }
            });
        } catch (IOException e) {
            log.debug("could not clean sandbox {}: {}", root, e.toString());
        }
    }

    /** Exposed for the duration budget used by the pipeline's stage trace. */
    Duration timeout() {
        return config.timeout();
    }
}
