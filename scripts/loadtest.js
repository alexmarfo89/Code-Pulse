// k6 webhook storm: sustained 200 signed pull_request deliveries per second.
//
//   k6 run -e GITHUB_WEBHOOK_SECRET=... scripts/loadtest.js
//   k6 run -e RATE=300 -e DURATION=10m -e GATEWAY_URL=https://codepulse.example.com scripts/loadtest.js
//
// The arrival rate is open-loop (ramping-arrival-rate): k6 starts RATE
// iterations per second regardless of how fast responses come back, so a slow
// pipeline shows up as latency and dropped iterations instead of quietly
// lowering the load the way a closed loop of VUs would.
//
// The webhook replies with the finished analysis, so http_req_duration is the
// end-to-end pipeline time and the thresholds below are the pipeline SLOs.
// The gateway's own p99 < 80ms budget cannot be seen from outside; read it
// from the Metrics page or Grafana while this runs.
//
// Deliveries are spread over REPOS repositories because the gateway rate
// limits each repository separately (RATE_LIMIT_RPS, default 20/s). With 50
// repos at 200/s each bucket sees 4/s, so a 429 here means a real problem.

import http from "k6/http";
import crypto from "k6/crypto";
import exec from "k6/execution";
import { check } from "k6";
import { Counter, Rate, Trend } from "k6/metrics";
import { textSummary } from "https://jslib.k6.io/k6-summary/0.0.2/index.js";

const GATEWAY_URL = (__ENV.GATEWAY_URL || "http://localhost:8081").replace(/\/$/, "");
const SECRET = __ENV.GITHUB_WEBHOOK_SECRET;
const RATE = Number(__ENV.RATE || 200);
const DURATION = __ENV.DURATION || "5m";
const RAMP = __ENV.RAMP || "1m";
const REPOS = Number(__ENV.REPOS || 50);
// k6 does not create directories; `make loadtest` points this into bench/.
const SUMMARY_PATH = __ENV.SUMMARY_PATH || "loadtest-summary.json";

if (!SECRET) {
  throw new Error("GITHUB_WEBHOOK_SECRET is required: k6 run -e GITHUB_WEBHOOK_SECRET=... scripts/loadtest.js");
}
if (!(RATE > 0) || !(REPOS > 0)) {
  throw new Error("RATE and REPOS must be positive numbers");
}

export const options = {
  discardResponseBodies: false,
  scenarios: {
    webhook_storm: {
      executor: "ramping-arrival-rate",
      startRate: Math.max(1, Math.round(RATE / 10)),
      timeUnit: "1s",
      // Each delivery holds a VU for the whole pipeline (~1s), so the pool
      // has to cover RATE x latency with headroom for the tail.
      preAllocatedVUs: Math.ceil(RATE * 1.5),
      maxVUs: Math.ceil(RATE * 5),
      stages: [
        { target: RATE, duration: RAMP },
        { target: RATE, duration: DURATION },
        { target: 0, duration: "15s" },
      ],
    },
  },
  thresholds: {
    // End-to-end pipeline SLOs.
    "http_req_duration{expected_response:true}": ["p(50)<1600", "p(95)<3000"],
    pipeline_ms: ["p(50)<1600", "p(95)<3000"],
    http_req_failed: ["rate<0.01"],
    rate_limited: ["rate<0.001"],
    degraded_ml: ["rate<0.05"],
    // Iterations k6 could not start because every VU was busy: the stack fell
    // behind the offered load.
    dropped_iterations: [`count<${Math.ceil(RATE * 5)}`],
    checks: ["rate>0.99"],
  },
  summaryTrendStats: ["avg", "min", "med", "p(90)", "p(95)", "p(99)", "max"],
};

const pipelineMs = new Trend("pipeline_ms", true);
const mlStageMs = new Trend("ml_stage_ms", true);
const rateLimited = new Rate("rate_limited");
const degradedMl = new Rate("degraded_ml");
const deliveries = new Counter("deliveries_accepted");

// A handful of realistic diffs per language. {n} varies per request so the
// pgvector index sees distinct embeddings rather than one point repeated.
const DIFFS = {
  java: [
    `--- a/src/main/java/com/acme/Service{n}.java
+++ b/src/main/java/com/acme/Service{n}.java
@@ -10,0 +10,9 @@
+    public Optional<Order> find{n}(UUID id) {
+        Objects.requireNonNull(id, "id");
+        return repository.findById(id);
+    }
+
+    public List<Order> open{n}() {
+        return repository.findAll().stream().filter(Order::isOpen).toList();
+    }
+
`,
    `--- a/src/main/java/com/acme/Sync{n}.java
+++ b/src/main/java/com/acme/Sync{n}.java
@@ -40,0 +40,10 @@
+    // TODO: retry on timeout
+    public void push{n}() {
+        try {
+            client.push(snapshot());
+        } catch (Exception e) {
+        }
+    }
+
+    private static final String API_KEY = "sk_live_{n}abcdefghijklmnop";
+
`,
  ],
  python: [
    `--- a/app/services/report_{n}.py
+++ b/app/services/report_{n}.py
@@ -1,0 +1,6 @@
+def summarise_{n}(items):
+    totals = defaultdict(int)
+    for item in items:
+        totals[item.kind] += item.amount
+    return dict(totals)
+
`,
    `--- a/app/api/session_{n}.py
+++ b/app/api/session_{n}.py
@@ -20,0 +20,7 @@
+def restore_{n}(blob):
+    return pickle.loads(base64.b64decode(blob))
+
+def evaluate_{n}(expression):
+    # FIXME: sandbox this
+    return eval(expression)
+
`,
  ],
  go: [
    `--- a/internal/store/order_{n}.go
+++ b/internal/store/order_{n}.go
@@ -12,0 +12,8 @@
+func (s *Store) Order{n}(ctx context.Context, id int64) (*Order, error) {
+	var out Order
+	if err := s.db.GetContext(ctx, &out, queryOrder, id); err != nil {
+		return nil, fmt.Errorf("load order %d: %w", id, err)
+	}
+	return &out, nil
+}
+
`,
    `--- a/internal/http/handler_{n}.go
+++ b/internal/http/handler_{n}.go
@@ -30,0 +30,7 @@
+func (h *Handler) Create{n}(w http.ResponseWriter, r *http.Request) {
+	body, _ := io.ReadAll(r.Body)
+	if err := json.Unmarshal(body, &h.req); err != nil {
+		panic(err)
+	}
+}
+
`,
  ],
  typescript: [
    `--- a/src/lib/format{n}.ts
+++ b/src/lib/format{n}.ts
@@ -1,0 +1,4 @@
+export function format{n}(value: number): string {
+  return new Intl.NumberFormat("en-US").format(value);
+}
+
`,
    `--- a/src/lib/render{n}.ts
+++ b/src/lib/render{n}.ts
@@ -5,0 +5,6 @@
+export function render{n}(html: string, el: HTMLElement) {
+  el.innerHTML = html;
+}
+
+const secret{n} = "AKIA{n}EXAMPLEKEY000";
+
`,
  ],
};
const LANGUAGES = Object.keys(DIFFS);

function pick(list, i) {
  return list[i % list.length];
}

export default function () {
  const seq = exec.scenario.iterationInTest;
  const language = pick(LANGUAGES, seq);
  const repo = `loadtest/service-${seq % REPOS}`;
  const number = 1000000 + seq;

  const body = JSON.stringify({
    action: "opened",
    number,
    pull_request: {
      id: 800000000 + seq,
      number,
      title: `Load test change ${seq}`,
      diff_url: `https://github.com/${repo}/pull/${number}.diff`,
      user: { login: "k6" },
    },
    repository: { full_name: repo },
    diff_text: pick(DIFFS[language], Math.floor(seq / LANGUAGES.length)).split("{n}").join(String(seq)),
    language,
  });

  const response = http.post(`${GATEWAY_URL}/webhook/github`, body, {
    headers: {
      "Content-Type": "application/json",
      "X-GitHub-Event": "pull_request",
      "X-GitHub-Delivery": `k6-${exec.vu.idInTest}-${seq}`,
      "X-Hub-Signature-256": `sha256=${crypto.hmac("sha256", SECRET, body, "hex")}`,
    },
    timeout: "30s",
    tags: { name: "POST /webhook/github" },
  });

  rateLimited.add(response.status === 429);

  let frame = null;
  if (response.status === 202) {
    try {
      frame = response.json();
    } catch (_) {
      frame = null;
    }
  }

  const ok = check(response, {
    "accepted (202)": (r) => r.status === 202,
    "returns an analysis frame": () => frame !== null && typeof frame.pipelineMs === "number",
  });
  if (!ok || frame === null) return;

  deliveries.add(1);
  pipelineMs.add(frame.pipelineMs);

  const ml = (frame.stages || []).find((s) => s.stage === "ml");
  if (ml) {
    degradedMl.add(ml.status === "degraded");
    if (ml.status === "ok") mlStageMs.add(ml.durationMs);
  }
}

export function handleSummary(data) {
  return {
    stdout: textSummary(data, { indent: "  ", enableColors: true }),
    [SUMMARY_PATH]: JSON.stringify(data, null, 2),
  };
}
