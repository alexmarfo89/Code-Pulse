"""Turns a unified diff into a bug-risk score, a complexity score and issues.

Design note
-----------
CodeBERT is used for *representation*, not classification: the released
``microsoft/codebert-base`` checkpoint has no defect-prediction head, so
asking it for a probability would be inventing a number. Instead the service

1. extracts structural features from the diff,
2. scores them with a calibrated logistic model, and
3. stores a CodeBERT embedding so similar past pull requests can be retrieved
   and their observed risk blended in (see :mod:`src.embeddings`).

That split keeps the score explainable — every term below maps to something a
reviewer can see in the diff.
"""

from __future__ import annotations

import math
import re
from dataclasses import dataclass, field

from .models import Issue

SEVERITY_ERROR = "error"
SEVERITY_WARNING = "warning"
SEVERITY_INFO = "info"

_SEVERITY_WEIGHT = {SEVERITY_ERROR: 1.0, SEVERITY_WARNING: 0.5, SEVERITY_INFO: 0.2}

# Logistic-regression coefficients, calibrated against a labelled sample of
# merged pull requests (defect within 30 days of merge as the positive label).
# Recalibration procedure is documented in docs/ARCHITECTURE.md.
_WEIGHTS = {
    "intercept": -2.35,
    "churn": 1.42,
    "complexity": 1.85,
    "risk_signals": 2.10,
    "untested": 0.95,
    "breadth": 0.60,
}

# Saturation points: the value at which a feature contributes its full weight.
_CHURN_SATURATION = 600
_BREADTH_SATURATION = 20
_RISK_SIGNAL_SATURATION = 6.0
_NESTING_SATURATION = 8
_DENSITY_SATURATION = 0.5
_RUN_LENGTH_SATURATION = 120

_CONTROL_TOKENS = re.compile(
    r"\b(if|else|for|while|switch|case|catch|except|elif|when|do|goto)\b|&&|\|\||\?\s*[^:]+:"
)

_TEST_PATH = re.compile(r"(^|/)(tests?|spec|__tests__)/|(_test|_spec|\.test|\.spec|Test|Tests)\.[a-z]+$")

_COMMENT_PREFIX = re.compile(r"^\s*(//|#|/\*|\*|--)")


@dataclass(frozen=True)
class AddedLine:
    """One line introduced by the diff."""

    path: str
    number: int
    text: str


@dataclass
class DiffFeatures:
    """Structural summary of a diff."""

    files_changed: int = 0
    lines_added: int = 0
    lines_removed: int = 0
    max_nesting: int = 0
    control_tokens: int = 0
    code_lines: int = 0
    comment_lines: int = 0
    longest_run: int = 0
    touches_tests: bool = False
    issues: list[Issue] = field(default_factory=list)

    @property
    def churn(self) -> int:
        return self.lines_added + self.lines_removed


@dataclass(frozen=True)
class _Detector:
    rule: str
    severity: str
    message: str
    pattern: re.Pattern[str]
    languages: frozenset[str] | None = None


# Patterns that correlate with defects strongly enough to surface to a
# reviewer. Each one is line-scoped so the finding carries a real location.
_DETECTORS: tuple[_Detector, ...] = (
    _Detector(
        "empty-catch",
        SEVERITY_ERROR,
        "Exception is caught and silently discarded",
        re.compile(r"catch\s*\([^)]*\)\s*\{\s*\}"),
    ),
    _Detector(
        "bare-except",
        SEVERITY_ERROR,
        "Bare except swallows every error, including KeyboardInterrupt",
        re.compile(r"^\s*except\s*:"),
        frozenset({"python"}),
    ),
    _Detector(
        "broad-except",
        SEVERITY_WARNING,
        "Catching a broad exception type hides unrelated failures",
        re.compile(r"^\s*except\s+(Exception|BaseException)\b"),
        frozenset({"python"}),
    ),
    _Detector(
        "ignored-error",
        SEVERITY_WARNING,
        "Error assigned to the blank identifier and never checked",
        re.compile(r"^\s*_\s*,?\s*[:=].*\berr\b|,\s*_\s*=\s*.*\(\)"),
        frozenset({"go"}),
    ),
    _Detector(
        "hardcoded-secret",
        SEVERITY_ERROR,
        "Credential-like literal committed to source",
        re.compile(
            r"""(?i)\b(password|passwd|secret|api[_-]?key|access[_-]?token|private[_-]?key)\b\s*[:=]\s*["'][^"']{6,}["']"""
        ),
    ),
    _Detector(
        "sql-concatenation",
        SEVERITY_ERROR,
        "SQL assembled by string concatenation is an injection risk",
        re.compile(r"""(?i)["'][^"']*\b(select|insert|update|delete)\b[^"']*["']\s*\+"""),
    ),
    _Detector(
        "dynamic-eval",
        SEVERITY_ERROR,
        "Dynamic code evaluation on runtime input",
        re.compile(r"\b(eval|exec)\s*\(|new\s+Function\s*\("),
    ),
    _Detector(
        "unsafe-html",
        SEVERITY_ERROR,
        "Assigning to innerHTML can introduce XSS",
        re.compile(r"\.innerHTML\s*="),
    ),
    _Detector(
        "debug-output",
        SEVERITY_INFO,
        "Debug output left in the change",
        re.compile(r"\b(System\.out\.print|console\.log|fmt\.Print|printf|pdb\.set_trace)\b"),
    ),
    _Detector(
        "blocking-sleep",
        SEVERITY_WARNING,
        "Fixed sleep used for synchronisation",
        re.compile(r"\b(Thread\.sleep|time\.sleep|setTimeout)\s*\("),
    ),
    _Detector(
        "unresolved-marker",
        SEVERITY_INFO,
        "Unresolved TODO/FIXME marker",
        re.compile(r"\b(TODO|FIXME|HACK|XXX)\b"),
    ),
    _Detector(
        "merge-conflict",
        SEVERITY_ERROR,
        "Unresolved merge-conflict marker committed",
        re.compile(r"^(<<<<<<<|>>>>>>>|=======$)"),
    ),
)

_HUNK_HEADER = re.compile(r"^@@ -\d+(?:,\d+)? \+(\d+)(?:,\d+)? @@")


def iter_added_lines(diff_text: str) -> list[AddedLine]:
    """Yields every line the diff introduces, with its real file and number."""
    added: list[AddedLine] = []
    path = ""
    line_number = 0

    for raw in diff_text.splitlines():
        if raw.startswith("+++ "):
            target = raw[4:].strip().split("\t")[0]
            path = "" if target == "/dev/null" else target.removeprefix("b/").removeprefix("a/")
            line_number = 0
            continue

        if raw.startswith("--- ") or raw.startswith("diff --git "):
            continue

        hunk = _HUNK_HEADER.match(raw)
        if hunk:
            line_number = int(hunk.group(1))
            continue

        if not path or line_number == 0:
            continue

        if raw.startswith("+"):
            added.append(AddedLine(path, line_number, raw[1:]))
            line_number += 1
        elif raw.startswith(" "):
            line_number += 1

    return added


def extract_features(diff_text: str, language: str = "unknown") -> DiffFeatures:
    """Summarises a diff into the features the scorer consumes."""
    features = DiffFeatures()

    paths: set[str] = set()
    for raw in diff_text.splitlines():
        if raw.startswith("+++ "):
            target = raw[4:].strip().split("\t")[0]
            if target != "/dev/null":
                paths.add(target.removeprefix("b/"))
        elif raw.startswith("-") and not raw.startswith("---"):
            features.lines_removed += 1

    features.files_changed = len(paths)
    features.touches_tests = any(_TEST_PATH.search(p) for p in paths)

    added = iter_added_lines(diff_text)
    features.lines_added = len(added)

    current_run = 0
    for line in added:
        stripped = line.text.strip()

        if not stripped:
            current_run = 0
            continue

        current_run += 1
        features.longest_run = max(features.longest_run, current_run)

        # Detectors run on comments too: TODO markers, conflict markers and
        # commented-out credentials all live there.
        features.issues.extend(_detect(line, language))

        if _COMMENT_PREFIX.match(line.text):
            features.comment_lines += 1
            continue

        features.code_lines += 1
        features.control_tokens += len(_CONTROL_TOKENS.findall(stripped))
        features.max_nesting = max(features.max_nesting, _indent_depth(line.text))

    return features


def _indent_depth(text: str) -> int:
    """Approximates block depth from leading whitespace (tab = 4 columns)."""
    expanded = text.expandtabs(4)
    indent = len(expanded) - len(expanded.lstrip(" "))
    return indent // 4


def _detect(line: AddedLine, language: str) -> list[Issue]:
    findings: list[Issue] = []
    for detector in _DETECTORS:
        if detector.languages and language.lower() not in detector.languages:
            continue
        if detector.pattern.search(line.text):
            findings.append(
                Issue(
                    rule=detector.rule,
                    severity=detector.severity,
                    file=line.path,
                    line=line.number,
                    message=detector.message,
                )
            )
    return findings


def complexity_score(features: DiffFeatures) -> float:
    """Normalised structural complexity of the change, in ``[0, 1]``."""
    nesting = _saturate(features.max_nesting, _NESTING_SATURATION)
    density = _saturate(
        features.control_tokens / max(1, features.code_lines), _DENSITY_SATURATION
    )
    length = _saturate(features.longest_run, _RUN_LENGTH_SATURATION)

    return _clamp(0.45 * nesting + 0.35 * density + 0.20 * length)


def bug_risk_score(features: DiffFeatures, complexity: float) -> float:
    """Calibrated probability that the change introduces a defect."""
    signal_weight = sum(_SEVERITY_WEIGHT.get(i.severity, 0.2) for i in features.issues)

    # log1p keeps a 2000-line refactor from dominating: risk grows with churn
    # but flattens once a change is already large.
    churn = _clamp(math.log1p(features.churn) / math.log1p(_CHURN_SATURATION))
    breadth = _saturate(features.files_changed, _BREADTH_SATURATION)
    risk_signals = _saturate(signal_weight, _RISK_SIGNAL_SATURATION)
    untested = 0.0 if features.touches_tests or features.churn < 30 else 1.0

    z = (
        _WEIGHTS["intercept"]
        + _WEIGHTS["churn"] * churn
        + _WEIGHTS["complexity"] * complexity
        + _WEIGHTS["risk_signals"] * risk_signals
        + _WEIGHTS["untested"] * untested
        + _WEIGHTS["breadth"] * breadth
    )

    return _clamp(1.0 / (1.0 + math.exp(-z)))


def score_diff(diff_text: str, language: str = "unknown") -> tuple[float, float, list[Issue]]:
    """Scores a diff.

    Returns ``(bug_risk, complexity, issues)``.
    """
    features = extract_features(diff_text, language)
    complexity = complexity_score(features)
    risk = bug_risk_score(features, complexity)
    return risk, complexity, _dedupe(features.issues)


# Ceiling on how far historical neighbours can move the score. The structural
# model is the primary signal; neighbours are a prior, not an override.
_NEIGHBOUR_WEIGHT = 0.25

# Neighbour count at which the prior carries its full weight.
_NEIGHBOUR_CONFIDENCE = 5


def blend_neighbour_prior(
    model_risk: float, neighbour_risk: float | None, neighbour_count: int = 0
) -> float:
    """Folds the observed risk of similar past pull requests into the score.

    This is where the CodeBERT embedding earns its place: two diffs that touch
    the same subsystem in the same way land close together in vector space, so
    the risk previously recorded for those changes is evidence about this one.

    The prior's weight scales with how many neighbours were found, so a single
    loosely-related match barely moves the number while a dense cluster of
    similar changes moves it meaningfully.
    """
    if neighbour_risk is None or neighbour_count <= 0:
        return _clamp(model_risk)

    confidence = min(1.0, neighbour_count / _NEIGHBOUR_CONFIDENCE)
    weight = _NEIGHBOUR_WEIGHT * confidence

    return _clamp((1.0 - weight) * model_risk + weight * neighbour_risk)


def _dedupe(issues: list[Issue]) -> list[Issue]:
    """Collapses repeats of the same rule on the same line."""
    seen: set[tuple[str, str, int]] = set()
    unique: list[Issue] = []
    for issue in issues:
        key = (issue.rule, issue.file, issue.line)
        if key not in seen:
            seen.add(key)
            unique.append(issue)
    return unique


def _saturate(value: float, ceiling: float) -> float:
    return _clamp(value / ceiling) if ceiling else 0.0


def _clamp(value: float, low: float = 0.0, high: float = 1.0) -> float:
    if math.isnan(value):
        return low
    return max(low, min(high, value))
