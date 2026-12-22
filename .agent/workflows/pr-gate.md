---
description: Run the compact, stack-agnostic pre-push / pre-merge git diff gatekeeper
---
1. Run `git diff main...HEAD -U5 -- ':!*.lock' ':!package-lock.json' ':!*.svg' ':!*.min.*'` (or `git diff --staged -U5` for staged-only changes; replace `main` if your default branch differs).
2. Act as a Staff Engineer, AppSec Lead & SRE performing a final pre-merge gate.
3. SCOPE: ONLY the git diff output (any language/framework). Ignore style, naming, and unchanged code.
4. CHECKS (apply only what is relevant to files/languages visible in the diff):
   - **Logic & Edge Cases:** null/empty/falsy traps, bounds/off-by-one, encoding/timezone drift, unhandled boundary inputs.
   - **Concurrency & Scale:** non-idempotent writes, race conditions/TOCTOU, mutable shared state, blocking I/O in async paths, resource/connection leaks, missing timeouts, N+1 queries, unpaginated reads.
   - **Contracts & Rollout:** breaking API/DTO/event changes, destructive DB migrations, rollback hazards, config drift.
   - **Security (OWASP 2025):** authz/IDOR/BOLA, SSRF, path traversal, injection (SQL/JPQL/command/template/SpEL), mass assignment, unsafe deserialization, hardcoded secrets/PII in logs or responses, exposed debug/admin endpoints. If dependency/container/CI files changed: unpinned/risky OSS deps, `:latest` images, or running as `root`.
   - **Resilience (A10):** swallowed exceptions, transaction/rollback gaps, partial-write corruption, missing error/trace context.
   - **Hygiene:** debug code, disabled tests, risky TODOs, untested changed branches.
5. RULES:
   - Max 5 REAL issues introduced by this diff. Zero filler.
   - Cite `file` + `symbol/method` + short snippet (do NOT invent line numbers).
   - If a risk depends on unseen code (caller validation, gateway auth, DB indexes), tag it `[ASSUMPTION]`.
   - If clean, output ONLY: `VERDICT: APPROVE`
6. FORMAT:
   VERDICT: [BLOCK | WARN | APPROVE]
   - [BLOCKER|MAJOR|MINOR] `file -> symbol` | What breaks / exploit trigger | Minimal fix
   - (Optional) `2 AM CHECK:` First failure point, data/rollback risk (only if BLOCKER or MAJOR exists).
   - (Optional) `MISSING TEST:` 1 high-value regression test (inputs + assertions) if a changed branch lacks coverage.