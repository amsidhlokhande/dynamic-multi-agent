---
description: Run the compact pre-push / pre-merge git diff gatekeeper
---
1. Run `git diff main...HEAD -U3 -- ':!*.lock' ':!package-lock.json' ':!*.svg' ':!*.min.*'` (or `git diff --staged -U3` if inspecting staged changes only).
2. Act as a Staff Engineer doing a final pre-merge gate.
3. SCOPE: ONLY the git diff output. Ignore style, naming, and unchanged code.
4. CHECKS:
   - Logic/edge cases (null, empty, bounds, off-by-one)
   - Concurrency/scale (non-idempotent writes, race conditions, leaks, missing timeouts, N+1)
   - Contracts/rollout (breaking API/DTO/event changes, unsafe DB migrations, config drift)
   - Security (injection, authz/IDOR, secrets/PII in logs or responses)
   - Resilience (swallowed errors, partial write corruption, missing error/trace context)
   - Tests & hygiene (untested changed branches, debug code, TODOs, disabled tests)
5. RULES: Report max 5 REAL issues introduced by this diff. No filler. If clean, output only "APPROVE".
6. FORMAT:
   VERDICT: [BLOCK | WARN | APPROVE]
   - [BLOCKER|MAJOR|MINOR] File:Line | What breaks | Trigger | Minimal fix
   MISSING TEST: 1 high-value test case (only if a branch lacks coverage)