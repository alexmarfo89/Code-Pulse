#!/usr/bin/env python3
"""Pushes sample pull requests through the CodePulse pipeline.

Signs each payload exactly as GitHub would, so the request exercises the real
webhook path rather than a bypass: HMAC verification, rate limiting, the
orchestrator's three analysis stages and the SSE fan-out all run.

    python scripts/seed.py --count 12

Requires the stack to be up (`make up`) and GITHUB_WEBHOOK_SECRET to match
whatever the gateway was started with.
"""

from __future__ import annotations

import argparse
import hashlib
import hmac
import json
import os
import random
import sys
import time
import urllib.error
import urllib.request
from dataclasses import dataclass

DEFAULT_GATEWAY = os.environ.get("GATEWAY_URL", "http://localhost:8081")


@dataclass(frozen=True)
class Sample:
    repo: str
    language: str
    diff: str


# Deliberately spread across the risk range: a couple of clean refactors, some
# ordinary changes, and a few with the patterns the scorer is built to catch.
SAMPLES: list[Sample] = [
    Sample(
        repo="acme/payments-api",
        language="java",
        diff="""--- a/src/main/java/com/acme/PaymentProcessor.java
+++ b/src/main/java/com/acme/PaymentProcessor.java
@@ -40,6 +40,18 @@ public class PaymentProcessor {
+    public Receipt charge(Account account, Money amount) {
+        if (account == null) {
+            return null;
+        }
+        // TODO: handle partial captures before the next release
+        var gateway = registry.lookup(account.region());
+        try {
+            return gateway.charge(account.token(), amount);
+        } catch (Exception e) {
+            e.printStackTrace();
+            return null;
+        }
+    }
""",
    ),
    Sample(
        repo="acme/payments-api",
        language="java",
        diff="""--- a/src/main/java/com/acme/Money.java
+++ b/src/main/java/com/acme/Money.java
@@ -12,4 +12,8 @@ public record Money(BigDecimal amount, Currency currency) {
+    public Money plus(Money other) {
+        requireSameCurrency(other);
+        return new Money(amount.add(other.amount), currency);
+    }
""",
    ),
    Sample(
        repo="acme/checkout-web",
        language="python",
        diff="""--- a/checkout/session.py
+++ b/checkout/session.py
@@ -22,6 +22,20 @@ class Session:
+    def restore(self, token):
+        raw = base64.b64decode(token)
+        data = pickle.loads(raw)
+        for key, value in data.items():
+            if key in self.ALLOWED:
+                if value is not None:
+                    if isinstance(value, str):
+                        if len(value) < 512:
+                            setattr(self, key, value)
+        return self
""",
    ),
    Sample(
        repo="acme/checkout-web",
        language="python",
        diff="""--- a/tests/test_session.py
+++ b/tests/test_session.py
@@ -8,3 +8,11 @@ def test_session_roundtrip():
+def test_restore_rejects_unknown_keys():
+    session = Session()
+    restored = session.restore(encode({"evil": "x"}))
+    assert not hasattr(restored, "evil")
""",
    ),
    Sample(
        repo="acme/edge-proxy",
        language="go",
        diff="""--- a/internal/router/route.go
+++ b/internal/router/route.go
@@ -55,6 +55,15 @@ func (r *Router) Handle(w http.ResponseWriter, req *http.Request) {
+	backend, err := r.pick(req.Host)
+	if err != nil {
+		panic(err)
+	}
+
+	// FIXME: no timeout on the upstream dial
+	conn, _ := net.Dial("tcp", backend.Addr)
+	defer conn.Close()
+	io.Copy(conn, req.Body)
""",
    ),
    Sample(
        repo="acme/edge-proxy",
        language="go",
        diff="""--- a/internal/router/health.go
+++ b/internal/router/health.go
@@ -3,6 +3,10 @@ package router
+// Healthy reports whether every backend answered its last probe.
+func (r *Router) Healthy() bool {
+	return r.failing.Load() == 0
+}
""",
    ),
]


def sign(secret: bytes, body: bytes) -> str:
    return "sha256=" + hmac.new(secret, body, hashlib.sha256).hexdigest()


def payload(sample: Sample, pr_number: int) -> dict:
    """Builds the subset of GitHub's pull_request event the gateway reads."""
    return {
        "action": "opened",
        "number": pr_number,
        "pull_request": {
            "id": 900_000_000 + pr_number,
            "number": pr_number,
            "title": f"Change {pr_number} in {sample.repo}",
            "diff_text": sample.diff,
            "user": {"login": "seed-bot"},
        },
        "repository": {"full_name": sample.repo, "language": sample.language},
    }


def deliver(gateway: str, secret: bytes, body: dict, delivery_id: str) -> tuple[int, str]:
    encoded = json.dumps(body).encode()
    request = urllib.request.Request(
        f"{gateway.rstrip('/')}/webhook/github",
        data=encoded,
        method="POST",
        headers={
            "Content-Type": "application/json",
            "X-GitHub-Event": "pull_request",
            "X-GitHub-Delivery": delivery_id,
            "X-Hub-Signature-256": sign(secret, encoded),
        },
    )

    try:
        with urllib.request.urlopen(request, timeout=60) as response:
            return response.status, response.read().decode()[:200]
    except urllib.error.HTTPError as error:
        return error.code, error.read().decode()[:200]
    except urllib.error.URLError as error:
        return 0, str(error.reason)


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--gateway", default=DEFAULT_GATEWAY)
    parser.add_argument("--count", type=int, default=len(SAMPLES))
    parser.add_argument(
        "--delay",
        type=float,
        default=0.75,
        help="Seconds between deliveries; keeps the gateway's rate limiter happy.",
    )
    parser.add_argument("--seed", type=int, default=None, help="Fixes PR numbering for reproducible runs.")
    args = parser.parse_args()

    secret = os.environ.get("GITHUB_WEBHOOK_SECRET", "")
    if not secret:
        print("GITHUB_WEBHOOK_SECRET is not set; it must match the gateway's.", file=sys.stderr)
        return 2

    rng = random.Random(args.seed)
    base = rng.randint(1000, 9000)

    delivered = 0
    for index in range(args.count):
        sample = SAMPLES[index % len(SAMPLES)]
        pr_number = base + index

        status, body = deliver(args.gateway, secret.encode(), payload(sample, pr_number), f"seed-{pr_number}")
        ok = 200 <= status < 300
        delivered += ok
        print(f"{'ok  ' if ok else 'FAIL'} #{pr_number} {sample.repo:<22} {status} {body if not ok else ''}".rstrip())

        if index + 1 < args.count:
            time.sleep(args.delay)

    print(f"\n{delivered}/{args.count} delivered. Open http://localhost:3000/dashboard to see them.")
    return 0 if delivered == args.count else 1


if __name__ == "__main__":
    sys.exit(main())
