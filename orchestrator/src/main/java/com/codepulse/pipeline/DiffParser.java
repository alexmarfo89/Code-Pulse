package com.codepulse.pipeline;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reconstructs the post-image of every file touched by a unified diff.
 *
 * <p>Static analysers work on source files, not diffs, so the changed regions
 * are rebuilt at their real line numbers. Regions the diff does not cover are
 * padded with blank lines: that keeps every reported line number aligned with
 * the pull request, which is what the dashboard and GitHub annotations need.
 */
public final class DiffParser {

    private static final Pattern HUNK_HEADER =
            Pattern.compile("^@@ -\\d+(?:,\\d+)? \\+(\\d+)(?:,(\\d+))? @@.*$");

    private DiffParser() {
    }

    /**
     * One reconstructed file.
     *
     * @param path       repository-relative path of the new file
     * @param content    post-image with un-diffed regions blanked out
     * @param addedLines line numbers introduced or modified by this diff
     */
    public record DiffFile(String path, String content, Set<Integer> addedLines) {

        public DiffFile {
            addedLines = Set.copyOf(addedLines);
        }

        public boolean isEmpty() {
            return content.isBlank();
        }
    }

    /** Parses a unified diff into its per-file post-images. */
    public static List<DiffFile> parse(String diff) {
        if (diff == null || diff.isBlank()) {
            return List.of();
        }

        List<DiffFile> files = new ArrayList<>();
        String currentPath = null;
        Map<Integer, String> lines = new LinkedHashMap<>();
        Set<Integer> added = new HashSet<>();
        int newLineNumber = 0;

        for (String line : diff.split("\n", -1)) {
            String text = stripTrailingCarriageReturn(line);

            if (text.startsWith("+++ ")) {
                flush(files, currentPath, lines, added);
                currentPath = normalisePath(text.substring(4).trim());
                lines = new LinkedHashMap<>();
                added = new HashSet<>();
                newLineNumber = 0;
                continue;
            }

            if (text.startsWith("--- ") || text.startsWith("diff --git ")
                    || text.startsWith("index ") || text.startsWith("similarity index")
                    || text.startsWith("rename ") || text.startsWith("new file mode")
                    || text.startsWith("deleted file mode")) {
                continue;
            }

            Matcher hunk = HUNK_HEADER.matcher(text);
            if (hunk.matches()) {
                newLineNumber = Integer.parseInt(hunk.group(1));
                continue;
            }

            if (currentPath == null || newLineNumber == 0) {
                continue;
            }

            if (text.startsWith("+")) {
                lines.put(newLineNumber, text.substring(1));
                added.add(newLineNumber);
                newLineNumber++;
            } else if (text.startsWith(" ")) {
                lines.put(newLineNumber, text.substring(1));
                newLineNumber++;
            } else if (text.startsWith("\\")) {
                // "\ No newline at end of file" — carries no content.
                continue;
            }
            // '-' lines exist only in the pre-image and consume no new-file
            // line number.
        }

        flush(files, currentPath, lines, added);
        return files;
    }

    private static void flush(List<DiffFile> files, String path, Map<Integer, String> lines, Set<Integer> added) {
        if (path == null || lines.isEmpty()) {
            return;
        }

        int lastLine = lines.keySet().stream().mapToInt(Integer::intValue).max().orElse(0);
        StringBuilder content = new StringBuilder();
        for (int i = 1; i <= lastLine; i++) {
            content.append(lines.getOrDefault(i, "")).append('\n');
        }

        files.add(new DiffFile(path, content.toString(), added));
    }

    private static String normalisePath(String raw) {
        if ("/dev/null".equals(raw)) {
            return null;
        }
        String path = raw;
        int tab = path.indexOf('\t');
        if (tab >= 0) {
            path = path.substring(0, tab);
        }
        if (path.startsWith("b/") || path.startsWith("a/")) {
            path = path.substring(2);
        }
        return path.isBlank() ? null : path;
    }

    private static String stripTrailingCarriageReturn(String line) {
        return line.endsWith("\r") ? line.substring(0, line.length() - 1) : line;
    }
}
