---
agent: "agent"
description: Run stack-agnostic code gatekeeper (DIFF, BRANCH <base>, or FULL repo audit)
---
1. **MODE SELECTION** (default to `DIFF` unless specified):
   - **`DIFF` (Default):** Run `git --no-pager diff main...HEAD -U5 -- ":!*.lock" ":!package-lock.json" ":!*.svg" ":!*.min.*"` (or `git --no-pager diff --staged -U5` for staged-only changes). Scope strictly to the diff. Max **5** real issues.
   - **`BRANCH <base-branch>` (Compare Current vs Given Branch):** Run `git --no-pager diff <base-branch>...HEAD -U5 -- ":!*.lock" ":!package-lock.json" ":!*.svg" ":!*.min.*"` (run `git fetch origin <base-branch>` first only if the branch is not found locally). Scope strictly to the newly added/changed code in the current branch (`HEAD`) relative to `<base-branch>`. Max **5** real issues.
   - **`FULL` (Repo Audit):** Inspect dependency manifests (`pom.xml`, `build.gradle`, `pyproject.toml`, `requirements.txt`, `package.json`), lockfiles, `Dockerfile`, CI configs, app configs, key source files, and any scanner output (`trivy`, `pip-audit`, `mvn dependency:tree`) if present. Max **10** prioritized issues.
2. Act as a Staff Engineer, AppSec Lead & SRE performing a production gate. Ignore style and naming nitpicks.
3. **CHECKS** (apply only what is relevant to files/languages in scope):
   - **Logic & Edge Cases:** null/empty/falsy traps, bounds/off-by-one, encoding/timezone drift, unhandled boundary inputs.
   - **Concurrency & Scale:** non-idempotent writes, race conditions/TOCTOU, mutable shared state, blocking I/O in async paths, resource/connection leaks, missing timeouts, N+1 queries, unpaginated reads.
   - **Contracts & Rollout:** breaking API/DTO/event changes, destructive DB migrations, rollback hazards, config drift.
   - **Security (OWASP 2025):** authz/IDOR/BOLA, SSRF, path traversal, injection (SQL/JPQL/command/template/SpEL), mass assignment, unsafe deserialization, hardcoded secrets/PII in logs or responses, exposed debug/admin endpoints.
   - **OSS & Supply Chain (A03):** unpinned/outdated/vulnerable deps, `:latest` base images, running as `root`, baked secrets, missing SCA/SBOM checks *(in `DIFF`/`BRANCH` mode, check only if manifests/Docker/CI changed)*.
   - **Resilience & Ops (A09/A10):** swallowed exceptions, transaction/rollback gaps, partial-write corruption, missing error/trace context *(in `FULL` mode, also check health/readiness probes, graceful shutdown, and DB indexes)*.
   - **Hygiene:** debug code, disabled tests, risky TODOs, untested changed branches.
4. **RULES:**
   - Zero filler. Sort by severity (`BLOCKER` -> `MAJOR` -> `MINOR`).
   - Cite `file` + `symbol/method` + short snippet (do NOT invent line numbers).
   - If a risk depends on unseen code (caller validation, gateway auth, DB indexes), tag it `[ASSUMPTION]`.
   - If clean, output ONLY: `VERDICT: APPROVE`
5. **FORMAT:**
   MODE: [DIFF | BRANCH:<base-branch> | FULL] | VERDICT: [BLOCK | WARN | APPROVE]
   - [BLOCKER|MAJOR|MINOR] `file -> symbol` | What breaks / exploit trigger | Minimal fix
   - (Optional) `PROD IMPACT:` Primary failure mode, blast radius / data risk, and rollback safety (only if BLOCKER or MAJOR exists).
   - (Optional) `MISSING TEST:` 1 high-value regression test (inputs + assertions) if a critical path lacks coverage.
   - (`FULL` mode only) `TOP 5 REMEDIATION PLAN:` Ranked fixes (1–5) with effort (`S`/`M`/`L`) and exact file/check.