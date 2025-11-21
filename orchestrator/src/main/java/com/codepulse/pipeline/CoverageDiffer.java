package com.codepulse.pipeline;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import com.codepulse.config.CodePulseProperties;
import com.codepulse.domain.CoverageDelta;
import com.codepulse.domain.CoverageSummary;
import com.codepulse.domain.FileCoverageDelta;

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
 * Computes the coverage delta for a pull request from two JaCoCo XML reports.
 *
 * <p>CI is expected to drop reports at
 * {@code <reports-dir>/<prEventId>/{base,head}/jacoco.xml}. When either side
 * is missing the stage reports "not measured" rather than inventing a zero
 * delta, which would otherwise read as "coverage is fine".
 */
@Component
public class CoverageDiffer {

    private static final Logger log = LoggerFactory.getLogger(CoverageDiffer.class);

    private static final String REPORT_FILENAME = "jacoco.xml";
    private static final String COUNTER_LINE = "LINE";
    private static final String COUNTER_BRANCH = "BRANCH";

    /** Files whose coverage moved least are dropped from the heatmap payload. */
    private static final int MAX_HEATMAP_FILES = 100;

    private final CodePulseProperties.Coverage config;

    public CoverageDiffer(CodePulseProperties properties) {
        this.config = properties.coverage();
    }

    /** Diffs baseline and head coverage for a pull-request event. */
    public Mono<CoverageDelta> diff(UUID prEventId) {
        if (!config.enabled()) {
            return Mono.just(CoverageDelta.unavailable());
        }

        return Mono.fromCallable(() -> diffBlocking(prEventId))
                .subscribeOn(Schedulers.boundedElastic())
                .timeout(config.timeout())
                .onErrorResume(error -> {
                    log.warn("coverage diff degraded for pr={}: {}", prEventId, error.toString());
                    return Mono.just(CoverageDelta.unavailable());
                });
    }

    private CoverageDelta diffBlocking(UUID prEventId) throws IOException {
        Path root = Path.of(config.reportsDir()).resolve(prEventId.toString());
        Path basePath = root.resolve("base").resolve(REPORT_FILENAME);
        Path headPath = root.resolve("head").resolve(REPORT_FILENAME);

        if (!Files.isReadable(basePath) || !Files.isReadable(headPath)) {
            log.debug("no coverage reports for pr={} under {}", prEventId, root);
            return CoverageDelta.unavailable();
        }

        Report before = parseReport(Files.readString(basePath, StandardCharsets.UTF_8));
        Report after = parseReport(Files.readString(headPath, StandardCharsets.UTF_8));

        return CoverageDelta.between(before.total(), after.total(), fileDeltas(before, after));
    }

    /** Parsed totals plus per-source-file summaries from one JaCoCo report. */
    record Report(CoverageSummary total, Map<String, CoverageSummary> files) {
    }

    /**
     * Parses a JaCoCo XML report.
     *
     * <p>Report-level totals are read from the {@code <counter>} elements that
     * are direct children of {@code <report>}. A descendant search would sum
     * every package and class counter as well and double count everything.
     */
    Report parseReport(String xml) {
        try {
            Document document = XmlSupport.parse(xml);
            Element report = document.getDocumentElement();
            if (report == null) {
                return new Report(CoverageSummary.EMPTY, Map.of());
            }

            CoverageSummary total = countersOf(directChildren(report, "counter"));

            Map<String, CoverageSummary> files = new LinkedHashMap<>();
            for (Element pkg : directChildren(report, "package")) {
                String packageName = pkg.getAttribute("name");
                for (Element sourceFile : directChildren(pkg, "sourcefile")) {
                    String path = packageName.isBlank()
                            ? sourceFile.getAttribute("name")
                            : packageName + "/" + sourceFile.getAttribute("name");
                    files.put(path, countersOf(directChildren(sourceFile, "counter")));
                }
            }

            return new Report(total, files);
        } catch (Exception e) {
            log.warn("could not parse JaCoCo report: {}", e.toString());
            return new Report(CoverageSummary.EMPTY, Map.of());
        }
    }

    private static CoverageSummary countersOf(List<Element> counters) {
        int coveredLines = 0;
        int missedLines = 0;
        int coveredBranches = 0;
        int missedBranches = 0;

        for (Element counter : counters) {
            int covered = StaticAnalyzer.parseInt(counter.getAttribute("covered"), 0);
            int missed = StaticAnalyzer.parseInt(counter.getAttribute("missed"), 0);

            switch (counter.getAttribute("type")) {
                case COUNTER_LINE -> {
                    coveredLines = covered;
                    missedLines = missed;
                }
                case COUNTER_BRANCH -> {
                    coveredBranches = covered;
                    missedBranches = missed;
                }
                default -> {
                    // INSTRUCTION, METHOD, CLASS and COMPLEXITY are not part
                    // of the delta we report.
                }
            }
        }

        return new CoverageSummary(coveredLines, missedLines, coveredBranches, missedBranches);
    }

    /**
     * Builds per-file deltas across the union of both reports, so files added
     * or deleted by the pull request still appear.
     */
    private static List<FileCoverageDelta> fileDeltas(Report before, Report after) {
        Set<String> paths = new java.util.LinkedHashSet<>(after.files().keySet());
        paths.addAll(before.files().keySet());

        List<FileCoverageDelta> deltas = new ArrayList<>(paths.size());
        for (String path : paths) {
            CoverageSummary b = before.files().getOrDefault(path, CoverageSummary.EMPTY);
            CoverageSummary a = after.files().getOrDefault(path, CoverageSummary.EMPTY);

            double delta = a.lineRatio() - b.lineRatio();
            if (delta == 0 && a.coveredLines() == b.coveredLines() && a.missedLines() == b.missedLines()) {
                continue;
            }

            deltas.add(new FileCoverageDelta(
                    path,
                    b.lineRatio(),
                    a.lineRatio(),
                    delta,
                    a.coveredLines() - b.coveredLines(),
                    a.missedLines() - b.missedLines()));
        }

        // Largest movements first, then cap: the payload is embedded in every
        // SSE frame and a monorepo report can list tens of thousands of files.
        deltas.sort(Comparator.comparingDouble((FileCoverageDelta d) -> Math.abs(d.lineCoverageDelta())).reversed());
        return deltas.size() <= MAX_HEATMAP_FILES ? deltas : List.copyOf(deltas.subList(0, MAX_HEATMAP_FILES));
    }

    private static List<Element> directChildren(Element parent, String tagName) {
        List<Element> matches = new ArrayList<>();
        NodeList children = parent.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node child = children.item(i);
            if (child.getNodeType() == Node.ELEMENT_NODE && tagName.equals(child.getNodeName())) {
                matches.add((Element) child);
            }
        }
        return matches;
    }
}
