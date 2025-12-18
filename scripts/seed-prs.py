#!/usr/bin/env python3
"""Pushes synthetic pull requests through the CodePulse pipeline.

Every delivery is signed exactly as GitHub signs it, so the request takes the
real path: HMAC verification, per-repository rate limiting, the orchestrator's
three concurrent stages, pgvector persistence and the SSE fan-out.

Diffs are generated, not replayed: each pull request gets its own mix of
files, languages and risk patterns, so the dashboard shows a realistic spread
instead of six samples on repeat. A fixed --seed reproduces a run exactly.

    python scripts/seed-prs.py                       # 200 PRs at 10/s
    python scripts/seed-prs.py --count 50 --rate 4
    python scripts/seed-prs.py --json out/run.json   # machine-readable summary

The webhook answers with the finished analysis, so the latency printed at the
end is the true end-to-end pipeline time, and the per-stage breakdown comes
from the orchestrator's own trace. scripts/bench-pipeline.sh builds on this.

Requires the stack to be up (`make up`) and GITHUB_WEBHOOK_SECRET to match the
gateway's. Standard library only.
"""

from __future__ import annotations

import argparse
import hashlib
import hmac
import json
import math
import os
import random
import string
import sys
import threading
import time
import urllib.error
import urllib.request
from collections import Counter
from concurrent.futures import ThreadPoolExecutor
from dataclasses import dataclass, field
from pathlib import Path

DEFAULT_GATEWAY = os.environ.get("GATEWAY_URL", "http://localhost:8081")

# The gateway meters webhooks per repository (RATE_LIMIT_RPS, default 20/s).
# Spreading deliveries over this many repositories keeps a 10/s seed run far
# below any single bucket.
REPOS = [
    f"acme/{name}"
    for name in (
        "payments-api", "checkout-web", "edge-proxy", "ledger", "identity",
        "search", "notifications", "catalog", "inventory", "pricing",
        "shipping", "analytics", "billing-ui", "mobile-bff", "feature-flags",
        "audit-log", "scheduler", "media", "reports", "gateway-sdk",
    )
]

AUTHORS = ["dana", "omar", "priya", "lukas", "mei", "tomas", "ade", "sofia", "kenji", "seed-bot"]

TITLES = [
    "Add {name} support", "Refactor {name}", "Fix {name} edge case", "Speed up {name}",
    "Handle {name} failures", "Extract {name} helper", "Tighten {name} validation",
    "Remove dead {name} code", "Cover {name} with tests", "Wire {name} into the API",
]

NOUNS = [
    "invoice", "session", "refund", "token", "cart", "ledger", "quota", "webhook",
    "export", "profile", "coupon", "shipment", "receipt", "retry", "cache",
]


@dataclass(frozen=True)
class Language:
    name: str
    ext: str
    comment: str
    source_dirs: tuple[str, ...]
    test_dir: str
    # Each block is a list of lines; {n} is replaced with a generated name.
    clean: tuple[tuple[str, ...], ...]
    risky: tuple[tuple[str, ...], ...]
    tests: tuple[tuple[str, ...], ...]


LANGUAGES: dict[str, Language] = {
    "java": Language(
        name="java",
        ext=".java",
        comment="//",
        source_dirs=("src/main/java/com/acme/core", "src/main/java/com/acme/api", "src/main/java/com/acme/billing"),
        test_dir="src/test/java/com/acme",
        clean=(
            (
                "    public Optional<{N}> find{N}(UUID id) {",
                "        Objects.requireNonNull(id, \"id\");",
                "        return repository.findById(id);",
                "    }",
            ),
            (
                "    public List<{N}> active{N}s() {",
                "        return repository.findAll().stream()",
                "                .filter({N}::isActive)",
                "                .sorted(Comparator.comparing({N}::createdAt))",
                "                .toList();",
                "    }",
            ),
            (
                "    private static Money total(List<Money> items) {",
                "        return items.stream().reduce(Money.ZERO, Money::plus);",
                "    }",
            ),
        ),
        risky=(
            (
                "    public {N} load{N}(String key) {",
                "        try {",
                "            return cache.get(key);",
                "        } catch (Exception e) {",
                "        }",
                "        return null;",
                "    }",
            ),
            (
                "    // TODO: retry on timeout before release",
                "    public void sync{N}() {",
                "        try {",
                "            client.push(snapshot());",
                "        } catch (IOException e) {",
                "            e.printStackTrace();",
                "        }",
                "    }",
            ),
            (
                "    private static final String API_KEY = \"sk_live_{secret}\";",
            ),
            (
                "    public void apply{N}(Request r) {",
                "        if (r != null) {",
                "            if (r.isValid()) {",
                "                if (r.amount() > 0) {",
                "                    if (r.account() != null) {",
                "                        if (!r.account().isFrozen()) {",
                "                            ledger.post(r);",
                "                        }",
                "                    }",
                "                }",
                "            }",
                "        }",
                "    }",
            ),
            (
                "    String query = \"SELECT * FROM {n} WHERE id = '\" + id + \"'\";",
                "    return jdbc.queryForList(query);",
            ),
        ),
        tests=(
            (
                "    @Test",
                "    void find{N}ReturnsEmptyForUnknownId() {",
                "        assertThat(service.find{N}(UUID.randomUUID())).isEmpty();",
                "    }",
            ),
        ),
    ),
    "python": Language(
        name="python",
        ext=".py",
        comment="#",
        source_dirs=("app/services", "app/api", "app/workers"),
        test_dir="tests",
        clean=(
            (
                "def get_{n}(session, {n}_id: int):",
                "    \"\"\"Returns the {n} or None when it does not exist.\"\"\"",
                "    return session.get({N}, {n}_id)",
            ),
            (
                "def summarise_{n}s(items):",
                "    totals = defaultdict(int)",
                "    for item in items:",
                "        totals[item.kind] += item.amount",
                "    return dict(totals)",
            ),
            (
                "@dataclass(frozen=True)",
                "class {N}Event:",
                "    id: int",
                "    created_at: datetime",
            ),
        ),
        risky=(
            (
                "def restore_{n}(blob):",
                "    return pickle.loads(base64.b64decode(blob))",
            ),
            (
                "def evaluate_{n}(expression):",
                "    # FIXME: sandbox this before exposing it",
                "    return eval(expression)",
            ),
            (
                "def fetch_{n}(url):",
                "    try:",
                "        return requests.get(url, verify=False).json()",
                "    except:",
                "        pass",
            ),
            (
                "AWS_SECRET_ACCESS_KEY = \"{secret}\"",
            ),
            (
                "def run_{n}(name):",
                "    os.system(\"convert \" + name + \" out.png\")",
            ),
        ),
        tests=(
            (
                "def test_get_{n}_missing(session):",
                "    assert get_{n}(session, -1) is None",
            ),
        ),
    ),
    "go": Language(
        name="go",
        ext=".go",
        comment="//",
        source_dirs=("internal/store", "internal/http", "internal/worker"),
        test_dir="internal/store",
        clean=(
            (
                "// {N}ByID returns the {n} with the given id.",
                "func (s *Store) {N}ByID(ctx context.Context, id int64) (*{N}, error) {",
                "\tvar out {N}",
                "\tif err := s.db.GetContext(ctx, &out, query{N}, id); err != nil {",
                "\t\treturn nil, fmt.Errorf(\"load {n} %d: %w\", id, err)",
                "\t}",
                "\treturn &out, nil",
                "}",
            ),
            (
                "func sum{N}s(items []{N}) (total int64) {",
                "\tfor _, it := range items {",
                "\t\ttotal += it.Amount",
                "\t}",
                "\treturn total",
                "}",
            ),
        ),
        risky=(
            (
                "func (h *Handler) {N}(w http.ResponseWriter, r *http.Request) {",
                "\tbody, _ := io.ReadAll(r.Body)",
                "\tvar req {N}Request",
                "\tif err := json.Unmarshal(body, &req); err != nil {",
                "\t\tpanic(err)",
                "\t}",
                "}",
            ),
            (
                "// TODO: add a dial timeout",
                "func dial{N}(addr string) net.Conn {",
                "\tconn, _ := net.Dial(\"tcp\", addr)",
                "\treturn conn",
                "}",
            ),
            (
                "var {n}Token = \"ghp_{secret}\"",
            ),
        ),
        tests=(
            (
                "func Test{N}ByIDMissing(t *testing.T) {",
                "\tif _, err := newTestStore(t).{N}ByID(context.Background(), -1); err == nil {",
                "\t\tt.Fatal(\"expected an error for a missing {n}\")",
                "\t}",
                "}",
            ),
        ),
    ),
    "typescript": Language(
        name="typescript",
        ext=".ts",
        comment="//",
        source_dirs=("src/lib", "src/api", "src/hooks"),
        test_dir="src/__tests__",
        clean=(
            (
                "export async function fetch{N}(id: string): Promise<{N}> {",
                "  const response = await api.get<{N}>(`/{n}s/${id}`);",
                "  return response.data;",
                "}",
            ),
            (
                "export function format{N}(value: number): string {",
                "  return new Intl.NumberFormat(\"en-US\").format(value);",
                "}",
            ),
        ),
        risky=(
            (
                "export function render{N}(html: string, el: HTMLElement) {",
                "  // eslint-disable-next-line",
                "  el.innerHTML = html;",
                "}",
            ),
            (
                "export function parse{N}(raw: any): any {",
                "  try {",
                "    return JSON.parse(raw);",
                "  } catch (e) {}",
                "}",
            ),
            (
                "const {n}Secret = \"{secret}\";",
            ),
        ),
        tests=(
            (
                "it(\"formats {n} values\", () => {",
                "  expect(format{N}(1234)).toBe(\"1,234\");",
                "});",
            ),
        ),
    ),
}

# Share of pull requests in each risk profile: probability that any given
# block in the diff is drawn from the risky set.
RISK_PROFILES = (("clean", 0.45, 0.0), ("ordinary", 0.40, 0.2), ("risky", 0.15, 0.6))


@dataclass(frozen=True)
class SyntheticPr:
    number: int
    repo: str
    language: str
    title: str
    author: str
    diff: str
    profile: str


def _render(block: tuple[str, ...], noun: str, rng: random.Random) -> list[str]:
    secret = "".join(rng.choices(string.ascii_letters + string.digits, k=24))
    mapping = {"{N}": noun.capitalize(), "{n}": noun, "{secret}": secret}
    rendered = []
    for line in block:
        for token, value in mapping.items():
            line = line.replace(token, value)
        rendered.append(line)
    return rendered


def _file_diff(path: str, added: list[str], comment: str, rng: random.Random) -> str:
    start = rng.randint(5, 240)
    context = [""]
    body = [f" {line}" for line in context] + [f"+{line}" for line in added]
    if rng.random() < 0.3:
        body.insert(len(context), f"-{comment} superseded implementation")
        removed = 1
    else:
        removed = 0
    old_len = len(context) + removed
    new_len = len(context) + len(added)
    header = f"--- a/{path}\n+++ b/{path}\n@@ -{start},{old_len} +{start},{new_len} @@\n"
    return header + "\n".join(body) + "\n"


def generate(index: int, base_number: int, rng: random.Random) -> SyntheticPr:
    language = LANGUAGES[rng.choice(list(LANGUAGES))]
    profile = rng.choices(RISK_PROFILES, weights=[p[1] for p in RISK_PROFILES])[0]
    noun = rng.choice(NOUNS)

    files = []
    for _ in range(rng.choices((1, 2, 3), weights=(5, 3, 2))[0]):
        lines: list[str] = []
        used: set[tuple[str, ...]] = set()
        for _ in range(rng.randint(1, 4)):
            pool = language.risky if rng.random() < profile[2] else language.clean
            fresh = [block for block in pool if block not in used]
            if not fresh:
                continue
            block = rng.choice(fresh)
            used.add(block)
            lines.extend(_render(block, noun, rng))
            lines.append("")
        if not lines:
            lines = _render(language.clean[0], noun, rng)
        path = f"{rng.choice(language.source_dirs)}/{noun.capitalize()}{rng.randint(1, 9)}{language.ext}"
        files.append(_file_diff(path, lines, language.comment, rng))

    # Roughly a third of pull requests ship a test alongside the change.
    if rng.random() < 0.35:
        test = _render(rng.choice(language.tests), noun, rng)
        files.append(_file_diff(f"{language.test_dir}/{noun}_test{language.ext}", test, language.comment, rng))

    return SyntheticPr(
        number=base_number + index,
        repo=REPOS[index % len(REPOS)],
        language=language.name,
        title=rng.choice(TITLES).format(name=noun),
        author=rng.choice(AUTHORS),
        diff="".join(files),
        profile=profile[0],
    )


def payload(pr: SyntheticPr) -> dict:
    """The subset of GitHub's pull_request event the gateway reads.

    diff_text and language sit at the top level: GitHub's own event carries
    only a diff_url, and the gateway's contract is that whatever relays the
    event attaches the fetched diff alongside it.
    """
    return {
        "action": "opened",
        "number": pr.number,
        "pull_request": {
            "id": 900_000_000 + pr.number,
            "number": pr.number,
            "title": pr.title,
            "diff_url": f"https://github.com/{pr.repo}/pull/{pr.number}.diff",
            "user": {"login": pr.author},
        },
        "repository": {"full_name": pr.repo},
        "diff_text": pr.diff,
        "language": pr.language,
    }


def sign(secret: bytes, body: bytes) -> str:
    return "sha256=" + hmac.new(secret, body, hashlib.sha256).hexdigest()


@dataclass
class Outcome:
    pr: SyntheticPr
    status: int
    client_ms: float
    attempts: int
    frame: dict | None = None
    error: str = ""


def deliver(gateway: str, secret: bytes, pr: SyntheticPr, timeout: float, retries: int) -> Outcome:
    encoded = json.dumps(payload(pr)).encode()
    headers = {
        "Content-Type": "application/json",
        "X-GitHub-Event": "pull_request",
        "X-GitHub-Delivery": f"seed-{pr.number}",
        "X-Hub-Signature-256": sign(secret, encoded),
    }

    attempt = 0
    while True:
        attempt += 1
        request = urllib.request.Request(
            f"{gateway.rstrip('/')}/webhook/github", data=encoded, method="POST", headers=headers
        )
        started = time.perf_counter()
        try:
            with urllib.request.urlopen(request, timeout=timeout) as response:
                raw = response.read()
                elapsed = (time.perf_counter() - started) * 1000
                try:
                    frame = json.loads(raw)
                except ValueError:
                    frame = None
                return Outcome(pr, response.status, elapsed, attempt, frame)
        except urllib.error.HTTPError as error:
            elapsed = (time.perf_counter() - started) * 1000
            detail = error.read().decode(errors="replace")[:200]
            # 429 and 503 are the gateway asking us to slow down; anything else
            # is a real rejection and retrying would only hide it.
            if error.code in (429, 503) and attempt <= retries:
                retry_after = error.headers.get("Retry-After")
                time.sleep(float(retry_after) if retry_after and retry_after.isdigit() else 0.5 * attempt)
                continue
            return Outcome(pr, error.code, elapsed, attempt, error=detail)
        except (urllib.error.URLError, TimeoutError, ConnectionError) as error:
            elapsed = (time.perf_counter() - started) * 1000
            reason = getattr(error, "reason", error)
            return Outcome(pr, 0, elapsed, attempt, error=str(reason))


def percentile(values: list[float], pct: float) -> float | None:
    """Nearest-rank percentile; None for an empty sample."""
    if not values:
        return None
    ordered = sorted(values)
    rank = max(1, min(len(ordered), math.ceil(pct / 100 * len(ordered))))
    return ordered[rank - 1]


def distribution(values: list[float]) -> dict:
    def rounded(value: float | None) -> float | None:
        return None if value is None else round(value, 1)

    return {
        "count": len(values),
        "p50": rounded(percentile(values, 50)),
        "p95": rounded(percentile(values, 95)),
        "p99": rounded(percentile(values, 99)),
        "max": rounded(max(values)) if values else None,
        "mean": rounded(sum(values) / len(values)) if values else None,
    }


@dataclass
class Summary:
    outcomes: list[Outcome] = field(default_factory=list)
    wall_seconds: float = 0.0

    def as_dict(self) -> dict:
        ok = [o for o in self.outcomes if 200 <= o.status < 300]
        frames = [o.frame for o in ok if isinstance(o.frame, dict)]

        stage_ms: dict[str, list[float]] = {}
        stage_status: dict[str, Counter] = {}
        for frame in frames:
            for stage in frame.get("stages") or []:
                name, status = stage.get("stage", "?"), stage.get("status", "?")
                stage_status.setdefault(name, Counter())[status] += 1
                if status != "skipped":
                    stage_ms.setdefault(name, []).append(float(stage.get("durationMs", 0)))

        risks = [float(f["bugRiskScore"]) for f in frames if "bugRiskScore" in f]
        return {
            "sent": len(self.outcomes),
            "delivered": len(ok),
            "statuses": dict(Counter(str(o.status) for o in self.outcomes)),
            "retries": sum(o.attempts - 1 for o in self.outcomes),
            "wall_seconds": round(self.wall_seconds, 3),
            "throughput_rps": round(len(ok) / self.wall_seconds, 2) if self.wall_seconds else 0.0,
            "client_ms": distribution([o.client_ms for o in ok]),
            "pipeline_ms": distribution([float(f["pipelineMs"]) for f in frames if "pipelineMs" in f]),
            "stage_ms": {name: distribution(values) for name, values in sorted(stage_ms.items())},
            "stage_status": {name: dict(counts) for name, counts in sorted(stage_status.items())},
            "bug_risk_mean": round(sum(risks) / len(risks), 4) if risks else None,
            "profiles": dict(Counter(o.pr.profile for o in self.outcomes)),
        }


def _ms(value: float | None) -> str:
    return "-" if value is None else f"{value:,.0f}ms"


def print_report(report: dict) -> None:
    print()
    print(f"delivered   {report['delivered']}/{report['sent']}   statuses {report['statuses']}   "
          f"retries {report['retries']}")
    print(f"wall time   {report['wall_seconds']:.1f}s   throughput {report['throughput_rps']} PR/s")
    print()
    print(f"{'':<16}{'p50':>10}{'p95':>10}{'p99':>10}{'max':>10}")
    rows = [("end to end", report["pipeline_ms"]), ("client", report["client_ms"])]
    rows += [(f"stage {name}", dist) for name, dist in report["stage_ms"].items()]
    for label, dist in rows:
        print(f"{label:<16}{_ms(dist['p50']):>10}{_ms(dist['p95']):>10}{_ms(dist['p99']):>10}{_ms(dist['max']):>10}")
    print()
    for name, counts in report["stage_status"].items():
        print(f"stage {name:<10} {counts}")
    if report["bug_risk_mean"] is not None:
        print(f"mean bug risk {report['bug_risk_mean']:.3f}   profiles {report['profiles']}")


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--gateway", default=DEFAULT_GATEWAY)
    parser.add_argument("--count", type=int, default=200)
    parser.add_argument("--rate", type=float, default=10.0, help="Deliveries started per second.")
    parser.add_argument("--concurrency", type=int, default=16, help="Maximum deliveries in flight.")
    parser.add_argument("--timeout", type=float, default=30.0, help="Per-request timeout in seconds.")
    parser.add_argument("--retries", type=int, default=3, help="Retries on 429/503 only.")
    parser.add_argument("--seed", type=int, default=None, help="Reproduce an earlier run exactly.")
    parser.add_argument("--json", type=Path, default=None, help="Write the summary as JSON to this path.")
    parser.add_argument("--quiet", action="store_true", help="Only print the summary.")
    args = parser.parse_args()

    if args.count < 1 or args.rate <= 0 or args.concurrency < 1:
        parser.error("--count, --rate and --concurrency must be positive")

    secret = os.environ.get("GITHUB_WEBHOOK_SECRET", "")
    if not secret:
        print("GITHUB_WEBHOOK_SECRET is not set; it must match the gateway's.", file=sys.stderr)
        return 2

    rng = random.Random(args.seed)
    base_number = rng.randint(10_000, 90_000)
    prs = [generate(i, base_number, rng) for i in range(args.count)]

    summary = Summary()
    lock = threading.Lock()

    def run(pr: SyntheticPr) -> None:
        outcome = deliver(args.gateway, secret.encode(), pr, args.timeout, args.retries)
        with lock:
            summary.outcomes.append(outcome)
            if not args.quiet:
                ok = 200 <= outcome.status < 300
                pipeline = outcome.frame.get("pipelineMs") if ok and outcome.frame else None
                detail = f"pipeline {pipeline}ms" if pipeline is not None else outcome.error
                print(f"{'ok  ' if ok else 'FAIL'} #{pr.number} {pr.repo:<22} {pr.language:<10} "
                      f"{outcome.status} {detail}".rstrip(), flush=True)

    print(f"seeding {args.count} pull requests at {args.rate:g}/s into {args.gateway}", flush=True)
    started = time.perf_counter()
    with ThreadPoolExecutor(max_workers=args.concurrency) as pool:
        for index, pr in enumerate(prs):
            # Start times are fixed up front, so slow responses do not slow
            # the schedule until all --concurrency slots are busy.
            delay = started + index / args.rate - time.perf_counter()
            if delay > 0:
                time.sleep(delay)
            pool.submit(run, pr)
    summary.wall_seconds = time.perf_counter() - started

    report = summary.as_dict()
    print_report(report)
    if args.json:
        args.json.parent.mkdir(parents=True, exist_ok=True)
        args.json.write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
        print(f"\nsummary written to {args.json}")

    print("\nOpen http://localhost:3000/dashboard to see the results.")
    return 0 if report["delivered"] == report["sent"] else 1


if __name__ == "__main__":
    sys.exit(main())
