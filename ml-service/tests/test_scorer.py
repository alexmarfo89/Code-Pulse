"""Tests for diff feature extraction and scoring."""

from __future__ import annotations

import pytest

from src.scorer import (
    SEVERITY_ERROR,
    SEVERITY_INFO,
    blend_neighbour_prior,
    bug_risk_score,
    complexity_score,
    extract_features,
    iter_added_lines,
    score_diff,
)

from .conftest import JAVA_DIFF, TRIVIAL_DIFF


class TestAddedLines:
    def test_tracks_real_file_and_line_numbers(self):
        diff = """--- a/app/Main.java
+++ b/app/Main.java
@@ -5,2 +5,4 @@
 class Main {
+  int a;
+  int b;
 }
"""
        lines = iter_added_lines(diff)

        assert [(line.path, line.number, line.text.strip()) for line in lines] == [
            ("app/Main.java", 6, "int a;"),
            ("app/Main.java", 7, "int b;"),
        ]

    def test_removed_lines_do_not_advance_the_counter(self):
        diff = """--- a/a.py
+++ b/a.py
@@ -1,3 +1,2 @@
 import os
-import sys
+import json
"""
        lines = iter_added_lines(diff)

        assert len(lines) == 1
        assert lines[0].number == 2

    def test_ignores_deletions_and_empty_diffs(self):
        assert iter_added_lines("") == []
        assert iter_added_lines("--- a/x\n+++ /dev/null\n@@ -1 +0,0 @@\n-gone\n") == []


class TestFeatureExtraction:
    def test_summarises_a_realistic_diff(self):
        features = extract_features(JAVA_DIFF, "java")

        assert features.files_changed == 1
        assert features.lines_added == 7
        assert features.control_tokens > 0
        assert features.max_nesting >= 3
        assert features.touches_tests is False

    def test_detects_test_files(self):
        diff = """--- a/src/test/java/app/PaymentServiceTest.java
+++ b/src/test/java/app/PaymentServiceTest.java
@@ -0,0 +1,1 @@
+class PaymentServiceTest {}
"""
        assert extract_features(diff, "java").touches_tests is True

    def test_comments_are_not_counted_as_code(self):
        diff = """--- a/a.py
+++ b/a.py
@@ -0,0 +1,3 @@
+# a comment
+# another comment
+value = 1
"""
        features = extract_features(diff, "python")

        assert features.comment_lines == 2
        assert features.code_lines == 1


class TestDetectors:
    @pytest.mark.parametrize(
        ("line", "language", "rule"),
        [
            ("        } catch (IOException e) {}", "java", "empty-catch"),
            ("except:", "python", "bare-except"),
            ("except Exception as exc:", "python", "broad-except"),
            ('    password = "hunter2000"', "python", "hardcoded-secret"),
            ('  query = "SELECT * FROM users WHERE id=" + userId', "java", "sql-concatenation"),
            ("  eval(user_input)", "python", "dynamic-eval"),
            ("  el.innerHTML = payload", "javascript", "unsafe-html"),
            ("  console.log(secretValue)", "javascript", "debug-output"),
            ("  Thread.sleep(500);", "java", "blocking-sleep"),
            ("  // TODO: handle the retry case", "java", "unresolved-marker"),
            ("<<<<<<< HEAD", "java", "merge-conflict"),
        ],
    )
    def test_flags_risky_patterns(self, line, language, rule):
        diff = f"--- a/a\n+++ b/a.file\n@@ -0,0 +1,1 @@\n+{line}\n"

        rules = {issue.rule for issue in extract_features(diff, language).issues}

        assert rule in rules

    def test_findings_carry_a_real_location(self):
        diff = """--- a/svc.py
+++ b/svc.py
@@ -20,0 +21,2 @@
+def run():
+    eval(payload)
"""
        issues = [i for i in extract_features(diff, "python").issues if i.rule == "dynamic-eval"]

        assert len(issues) == 1
        assert issues[0].file == "svc.py"
        assert issues[0].line == 22

    def test_language_scoped_detectors_do_not_leak(self):
        diff = "--- a/a\n+++ b/a.java\n@@ -0,0 +1,1 @@\n+except:\n"

        rules = {issue.rule for issue in extract_features(diff, "java").issues}

        assert "bare-except" not in rules

    def test_clean_code_produces_no_findings(self):
        diff = """--- a/a.py
+++ b/a.py
@@ -0,0 +1,2 @@
+def add(a, b):
+    return a + b
"""
        assert extract_features(diff, "python").issues == []


class TestScores:
    def test_scores_are_bounded(self):
        for diff, language in ((JAVA_DIFF, "java"), (TRIVIAL_DIFF, "markdown"), ("", "unknown")):
            risk, complexity, _ = score_diff(diff, language)
            assert 0.0 <= risk <= 1.0
            assert 0.0 <= complexity <= 1.0

    def test_a_prose_change_scores_lower_than_risky_code(self):
        trivial_risk, trivial_complexity, _ = score_diff(TRIVIAL_DIFF, "markdown")
        risky_risk, risky_complexity, issues = score_diff(JAVA_DIFF, "java")

        assert risky_risk > trivial_risk
        assert risky_complexity > trivial_complexity
        assert any(issue.rule == "empty-catch" for issue in issues)

    def test_complexity_rises_with_nesting(self):
        flat = extract_features("--- a/a\n+++ b/a.java\n@@ -0,0 +1,1 @@\n+int x = 1;\n", "java")
        nested = extract_features(
            "--- a/a\n+++ b/a.java\n@@ -0,0 +1,1 @@\n+" + " " * 24 + "if (x) { y(); }\n", "java"
        )

        assert complexity_score(nested) > complexity_score(flat)

    def test_risk_rises_with_churn(self):
        def diff_of(n: int) -> str:
            body = "".join(f"+    value{i} = compute({i})\n" for i in range(n))
            return f"--- a/a.py\n+++ b/a.py\n@@ -0,0 +1,{n} @@\n{body}"

        small = score_diff(diff_of(5), "python")[0]
        large = score_diff(diff_of(300), "python")[0]

        assert large > small

    def test_untested_large_changes_score_higher(self):
        body = "".join(f"+    step{i}()\n" for i in range(60))
        untested = f"--- a/a.py\n+++ b/src/a.py\n@@ -0,0 +1,60 @@\n{body}"
        tested = untested + f"--- a/b\n+++ b/tests/test_a.py\n@@ -0,0 +1,60 @@\n{body}"

        assert score_diff(untested, "python")[0] > score_diff(tested, "python")[0]

    def test_duplicate_findings_on_one_line_are_collapsed(self):
        diff = "--- a/a\n+++ b/a.py\n@@ -0,0 +1,1 @@\n+  # TODO TODO FIXME\n"

        issues = score_diff(diff, "python")[2]

        assert len([i for i in issues if i.rule == "unresolved-marker"]) == 1

    def test_severity_weighting_reaches_error_findings(self):
        issues = score_diff(JAVA_DIFF, "java")[2]

        assert any(issue.severity == SEVERITY_ERROR for issue in issues)
        assert all(issue.severity in {SEVERITY_ERROR, "warning", SEVERITY_INFO} for issue in issues)

    def test_nan_features_cannot_poison_the_score(self):
        features = extract_features(TRIVIAL_DIFF, "markdown")
        features.code_lines = 0

        assert 0.0 <= bug_risk_score(features, float("nan")) <= 1.0


class TestNeighbourPrior:
    def test_no_neighbours_leaves_the_score_untouched(self):
        assert blend_neighbour_prior(0.4, None, 0) == 0.4
        assert blend_neighbour_prior(0.4, 0.9, 0) == 0.4

    def test_neighbours_pull_the_score_toward_history(self):
        blended = blend_neighbour_prior(0.4, 0.9, 5)

        assert 0.4 < blended <= 0.4 + 0.25 * 0.5 + 1e-9

    def test_confidence_scales_with_neighbour_count(self):
        one = blend_neighbour_prior(0.4, 0.9, 1)
        many = blend_neighbour_prior(0.4, 0.9, 5)

        assert 0.4 < one < many

    def test_result_stays_bounded(self):
        assert 0.0 <= blend_neighbour_prior(1.0, 1.0, 50) <= 1.0
        assert 0.0 <= blend_neighbour_prior(0.0, 0.0, 50) <= 1.0
