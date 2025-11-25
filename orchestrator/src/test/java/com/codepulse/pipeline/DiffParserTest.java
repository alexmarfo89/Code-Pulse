package com.codepulse.pipeline;

import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class DiffParserTest {

    @Test
    @DisplayName("reconstructs the post-image at the pull request's real line numbers")
    void reconstructsPostImageAtRealLineNumbers() {
        String diff = """
                diff --git a/src/Main.java b/src/Main.java
                index 1234567..89abcde 100644
                --- a/src/Main.java
                +++ b/src/Main.java
                @@ -1,3 +1,4 @@
                 package app;
                +import java.util.List;
                 class Main {
                 }
                """;

        List<DiffParser.DiffFile> files = DiffParser.parse(diff);

        assertThat(files).hasSize(1);
        DiffParser.DiffFile file = files.get(0);
        assertThat(file.path()).isEqualTo("src/Main.java");
        assertThat(file.content()).isEqualTo("""
                package app;
                import java.util.List;
                class Main {
                }
                """);
        assertThat(file.addedLines()).containsExactly(2);
    }

    @Test
    @DisplayName("pads gaps between hunks so later line numbers stay aligned")
    void padsGapsBetweenHunks() {
        String diff = """
                --- a/src/App.java
                +++ b/src/App.java
                @@ -1,1 +1,1 @@
                 package app;
                @@ -40,2 +40,3 @@
                 void run() {
                +  log();
                 }
                """;

        DiffParser.DiffFile file = DiffParser.parse(diff).get(0);
        String[] lines = file.content().split("\n", -1);

        assertThat(lines[0]).isEqualTo("package app;");
        assertThat(lines[1]).isEmpty();
        assertThat(lines[38]).isEmpty();
        assertThat(lines[39]).isEqualTo("void run() {");
        assertThat(lines[40]).isEqualTo("  log();");
        assertThat(file.addedLines()).containsExactly(41);
    }

    @Test
    @DisplayName("removed lines do not consume new-file line numbers")
    void removedLinesDoNotShiftNumbering() {
        String diff = """
                --- a/a.py
                +++ b/a.py
                @@ -1,3 +1,2 @@
                 import os
                -import sys
                +import json
                """;

        DiffParser.DiffFile file = DiffParser.parse(diff).get(0);

        assertThat(file.content()).isEqualTo("import os\nimport json\n");
        assertThat(file.addedLines()).containsExactly(2);
    }

    @Test
    @DisplayName("handles multiple files in one diff")
    void handlesMultipleFiles() {
        String diff = """
                --- a/one.go
                +++ b/one.go
                @@ -0,0 +1,1 @@
                +package one
                --- a/two.go
                +++ b/two.go
                @@ -0,0 +1,1 @@
                +package two
                """;

        List<DiffParser.DiffFile> files = DiffParser.parse(diff);

        assertThat(files).extracting(DiffParser.DiffFile::path).containsExactly("one.go", "two.go");
        assertThat(files.get(1).content()).isEqualTo("package two\n");
    }

    @Test
    @DisplayName("skips deletions and empty input")
    void skipsDeletionsAndEmptyInput() {
        assertThat(DiffParser.parse(null)).isEmpty();
        assertThat(DiffParser.parse("   ")).isEmpty();
        assertThat(DiffParser.parse("--- a/gone.txt\n+++ /dev/null\n@@ -1 +0,0 @@\n-bye\n")).isEmpty();
    }

    @Test
    @DisplayName("tolerates CRLF line endings")
    void toleratesCarriageReturns() {
        String diff = "--- a/x.java\r\n+++ b/x.java\r\n@@ -0,0 +1,1 @@\r\n+class X {}\r\n";

        DiffParser.DiffFile file = DiffParser.parse(diff).get(0);

        assertThat(file.path()).isEqualTo("x.java");
        assertThat(file.content()).isEqualTo("class X {}\n");
    }
}
