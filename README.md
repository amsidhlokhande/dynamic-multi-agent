# Dynamic Trip Planner (`dynamic-trip-planner`)

A Spring Boot + Spring AI **dynamic multi-agent trip planning service** that uses a Supervisor LLM to orchestrate four specialist agents (Research, Budget, Itinerary, Review) in a bounded, self-correcting loop—with **deterministic Java validation and `BigDecimal` cost calculation** acting as guardrails at every step.

---

## Index

1. [About the Service](#1-about-the-service)
   - [Core Design Principles](#core-design-principles)
   - [Technology Stack](#technology-stack)
   - [Known Scope & Non-Goals](#known-scope--non-goals)
2. [Architecture & Inside Details](#2-architecture--inside-details)
   - [Workflow Flowchart](#workflow-flowchart)
   - [Request Sequence Diagram](#request-sequence-diagram)
   - [Project Structure](#project-structure)
   - [Component Internals & Bean Wiring](#component-internals--bean-wiring)
   - [Prompt Templates & Placeholder Contracts](#prompt-templates--placeholder-contracts)
   - [Dynamic Supervisor Loop & Allowed Actions](#dynamic-supervisor-loop--allowed-actions)
   - [State Invalidation Rules](#state-invalidation-rules)
   - [Deterministic Java Guardrails & Cost Calculation](#deterministic-java-guardrails--cost-calculation)
   - [Workflow Statuses, Messages & Execution Trace Behavior](#workflow-statuses-messages--execution-trace-behavior)
   - [Logging & Observability](#logging--observability)
3. [Configuration Reference](#3-configuration-reference)
4. [API Reference & Complete Data Contracts](#4-api-reference--complete-data-contracts)
   - [Endpoint Summary](#endpoint-summary)
   - [Top-Level Request & Response DTOs](#top-level-request--response-dtos)
   - [Nested DTOs & Enums](#nested-dtos--enums)
5. [OpenAPI & Scalar Documentation](#5-openapi--scalar-documentation)
6. [Local Setup on Windows](#6-local-setup-on-windows)
7. [Docker Desktop Setup on Windows](#7-docker-desktop-setup-on-windows)
8. [Postman Collection (Sample Requests & Expected Responses)](#8-postman-collection-sample-requests--expected-responses)
   - [Import Instructions](#import-instructions)
   - [Included Requests](#included-requests)
   - [Inline Sample Requests & Expected Responses](#inline-sample-requests--expected-responses)
9. [Troubleshooting & Operational Notes](#9-troubleshooting--operational-notes)

---

## 1. About the Service

`dynamic-trip-planner` exposes a REST endpoint (`POST /app/api/v1/trips/plan`) that accepts a destination, trip duration (`1–14` days), budget (**INR only**), and optional free-text preferences. Instead of executing a hardcoded sequential pipeline, a **Supervisor Agent** inspects the current `TripState`, execution history, Java itinerary-validation issues, allowed actions, and remaining step budget on every iteration, then dynamically selects the next specialist agent (or terminates with `FINISH` or `STOP`).

### Core Design Principles

- **Dynamic Orchestration, Not a Fixed Pipeline**: The supervisor can re-run `BUDGET` to pick cheaper existing options, re-run `RESEARCH` for genuinely different alternatives, revise `ITINERARY` when structural checks or qualitative review fail, or terminate early with `STOP` if a budget is infeasible.
- **LLMs Propose; Java Calculates & Validates**: The Budget Agent never computes the final total—it only selects IDs from the current research output. Java calculates `accommodationCost`, `transportCost`, `foodCost`, `activityCost`, `totalCost`, and `withinBudget` using `BigDecimal`.
- **Fail-Safe State Invalidation**: `TripState` is an immutable Java record whose `with*` methods automatically clear downstream artifacts whenever an upstream artifact is replaced, preventing stale budgets, itineraries, or reviews.
- **Request-Local State & Zero Persistence**: Every request starts with a fresh `TripState.start(request)` and local `ArrayList<WorkflowStep> history`. There is no database, cache, or cross-request session memory.
- **INR-Only & Unverified Estimates**: All prompts and validations assume Indian Rupees (INR). Returned plans explicitly state that prices and availability are unverified estimates.
- **Bounded Execution**: The supervisor loop is capped by `trip.workflow.max-steps` (default `12`), guaranteeing termination even if the LLM keeps looping.

### Technology Stack

| Component | Version / Artifact |
| --- | --- |
| Java | `21` |
| Spring Boot | `4.2.1` (`spring-boot-starter-webmvc`, `spring-boot-starter-webmvc-test`) |
| Spring AI | `2.1.1` (`spring-ai-starter-model-openai`, BOM `spring-ai-bom`) |
| Default LLM Provider | Any OpenAI-compatible API via `SPRING_AI_OPENAI_BASE_URL`, `OPENAI_API_KEY`, `SPRING_AI_OPENAI_CHAT_MODEL` (verified with Groq `openai/gpt-oss-120b`) |
| OpenAPI & Scalar UI | `springdoc-openapi-starter-webmvc-scalar:3.3.0` (`scalar-webmvc` `0.12.3`) |
| Build Tool | Maven (`spring-boot-maven-plugin`) |
| Packaged Artifact | `target/dynamic-trip-planner-0.0.1-SNAPSHOT.jar` |
| Main Class | `com.amsidh.mvc.DynamicTripApplication` |
| Default Server | Embedded Tomcat at `http://localhost:8081/app/api/v1` |

### Known Scope & Non-Goals

- **No authentication / Spring Security** configured.
- **No Spring Boot Actuator** health/metrics endpoints configured.
- **No persistence or async job queue** — requests run synchronously end-to-end.
- **Automated unit & workflow tests** live under `src/test/` (mocked `ChatClient` / `TripAgents` / `SupervisorAgent`—no live API calls required).
- **No `Dockerfile` or `docker-compose.yml`** is committed yet (copy-paste templates are provided in [Section 7](#7-docker-desktop-setup-on-windows)).

---

## 2. Architecture & Inside Details

### Workflow Flowchart

```mermaid
flowchart TD
    A["POST /app/api/v1/trips/plan"] --> B["DynamicTripOrchestrator.validateRequest()"]
    B -- "Invalid" --> B1["HTTP 400 Bad Request (no LLM call)"]
    B -- "Valid" --> C["TripState.start(request) + empty history"]
    C --> D{"step <= maxSteps (12)"}
    D -- "No" --> E{"TripChecks.complete(state)?"}
    E -- "Yes" --> F["HTTP 200 COMPLETED (at step limit)"]
    E -- "No" --> G["HTTP 200 STEP_LIMIT_REACHED"]
    D -- "Yes" --> H["Compute allowedActions(state)"]
    H --> I["SupervisorAgent.decide(..., remainingSteps)"]
    I -- "RuntimeException" --> J["HTTP 200 SUPERVISOR_ERROR"]
    I -- "null / invalid action / blank reason" --> K["HTTP 200 INVALID_DECISION"]
    I -- "Valid decision" --> L["Append WorkflowStep to history"]
    L --> M{"decision.action"}
    M -- "RESEARCH" --> R["TripAgents.research() -> TripChecks.validateResearch() -> state.withResearch()"]
    M -- "BUDGET" --> BU["TripAgents.budget() -> Java BigDecimal math -> state.withBudget()"]
    M -- "ITINERARY" --> IT["TripAgents.itinerary() -> log TripChecks.itineraryIssues() -> state.withItinerary()"]
    M -- "REVIEW" --> RV["TripAgents.review() -> structural checks -> state.withReview()"]
    M -- "FINISH" --> FN["HTTP 200 COMPLETED"]
    M -- "STOP" --> ST["HTTP 200 STOPPED (message = decision.reason)"]
    R -- "RuntimeException" --> AE["HTTP 200 AGENT_ERROR"]
    BU -- "RuntimeException" --> AE
    IT -- "RuntimeException" --> AE
    RV -- "RuntimeException" --> AE
    R --> D
    BU --> D
    IT --> D
    RV --> D
```

### Request Sequence Diagram

```mermaid
sequenceDiagram
    participant C as Client / Postman
    participant TC as TripController
    participant O as DynamicTripOrchestrator
    participant S as SupervisorAgent
    participant A as TripAgents
    participant K as TripChecks
    participant LLM as OpenAI ChatModel

    C->>TC: POST /app/api/v1/trips/plan (TripRequest)
    TC->>O: plan(request)
    O->>O: validateRequest(request)
    loop step = 1..maxSteps
        O->>K: allowedActions(state) / itineraryIssues / complete
        O->>S: decide(state, history, allowed, maxSteps - step + 1)
        S->>LLM: supervisorClient.entity(SupervisorDecision)
        LLM-->>S: SupervisorDecision
        S-->>O: decision
        O->>O: validDecision(decision, allowed) -> history.add(step)
        alt RESEARCH / BUDGET / ITINERARY / REVIEW
            O->>A: invoke selected specialist
            A->>LLM: <agent>Client.entity(<ResultDTO>)
            LLM-->>A: structured DTO
            A->>K: validateResearch / BigDecimal budget / review checks
            A-->>O: validated result
            O->>O: state.with<Result>() (clears downstream fields)
        else FINISH
            O-->>TC: TripResponse(COMPLETED, ...)
        else STOP
            O-->>TC: TripResponse(STOPPED, decision.reason(), ...)
        end
    end
    TC-->>C: HTTP 200 JSON (TripResponse)
```

### Project Structure

```text
dynamic-multi-agent/
├── pom.xml                                        # Maven config (Spring Boot 4.2.1, Spring AI 2.1.1, Scalar 3.3.0)
├── README.md                                      # This documentation
├── postman/
│   └── dynamic-trip-planner.postman_collection.json
└── src/main/
    ├── java/com/amsidh/mvc/
    │   ├── DynamicTripApplication.java            # @SpringBootApplication entry point
    │   ├── config/
    │   │   ├── AgentConfiguration.java            # Declares 5 named ChatClient beans
    │   │   ├── AgentProperties.java               # Binds & validates trip.agents.* prompt resources at startup
    │   │   └── OpenApiConfiguration.java          # Custom OpenAPI 3.1 title, version, and description
    │   ├── controller/
    │   │   └── TripController.java                # POST /trips/plan REST controller
    │   ├── dto/                                   # Immutable Java records & enums
    │   │   ├── AccommodationOption.java
    │   │   ├── AttractionOption.java
    │   │   ├── BudgetProposal.java
    │   │   ├── BudgetResult.java
    │   │   ├── ChildInfo.java
    │   │   ├── DayPlan.java
    │   │   ├── ItineraryResult.java
    │   │   ├── NextAction.java
    │   │   ├── ResearchResult.java
    │   │   ├── ReviewResult.java
    │   │   ├── SupervisorDecision.java
    │   │   ├── TransportOption.java
    │   │   ├── TripRequest.java
    │   │   ├── TripResponse.java
    │   │   ├── TripState.java
    │   │   ├── TripType.java
    │   │   ├── WorkflowStatus.java
    │   │   └── WorkflowStep.java
    │   ├── service/
    │   │   ├── DynamicTripOrchestrator.java       # Core supervisor loop, validation, state transitions, logging
    │   │   ├── SupervisorAgent.java               # Invokes supervisorClient -> SupervisorDecision
    │   │   └── TripAgents.java                    # Invokes 4 specialist clients + Java BigDecimal math
    │   └── util/
    │       └── TripChecks.java                    # Multi-pax room/vehicle math, validation, compactState/compactHistory
    └── resources/
        ├── application.yaml                       # Server, OpenAI, workflow, prompts, Springdoc/Scalar, logging
        └── prompts/
            ├── supervisor.txt                     # Supervisor system prompt
            ├── supervisor-user.txt                # Supervisor user prompt template
            ├── research.txt                       # Research specialist system prompt
            ├── budget.txt                         # Budget specialist system prompt
            ├── itinerary.txt                      # Itinerary specialist system prompt
            ├── review.txt                         # Review specialist system prompt
            └── agent-user.txt                     # Shared user prompt template for all 4 specialists
└── src/test/java/com/amsidh/mvc/                  # 29 unit & workflow tests (no live LLM calls)
    ├── dto/TripStateTest.java
    ├── service/DynamicTripOrchestratorTest.java
    ├── service/TripAgentsTest.java
    └── util/TripChecksTest.java
```

### Component Internals & Bean Wiring

1. **`AgentProperties` (`config/AgentProperties.java`)**
   - Bound via `@ConfigurationProperties(prefix = "trip.agents")`.
   - Compact constructor validates **at application startup** that all 5 specs (`research`, `budget`, `itinerary`, `review`, `supervisor`) are non-null, and each spec's `system-prompt` and `user-prompt` `Resource` is non-null, exists (`prompt.exists()`), and is non-blank when read as UTF-8. Missing or blank prompt files fail fast during startup.

2. **`AgentConfiguration` (`config/AgentConfiguration.java`)**
   - Uses `@Configuration(proxyBeanMethods = false)` and `@EnableConfigurationProperties(AgentProperties.class)`.
   - Registers **5 distinct `ChatClient` beans** backed by the single auto-configured OpenAI `ChatModel`, binding each bean's `defaultSystem(spec.systemPrompt())`:
     - `researchClient`
     - `budgetClient`
     - `itineraryClient`
     - `reviewClient`
     - `supervisorClient`

3. **`TripController` (`controller/TripController.java`)**
   - Annotated with `@RestController` and `@RequestMapping("/trips")`.
   - Single method: `@PostMapping("/plan") public TripResponse plan(@RequestBody TripRequest request)`.
   - Combined with `server.servlet.context-path=/app/api/v1`, the full path is `POST /app/api/v1/trips/plan`.

4. **`DynamicTripOrchestrator` (`service/DynamicTripOrchestrator.java`)**
   - Constructor injects `SupervisorAgent`, `TripAgents`, and `@Value("${trip.workflow.max-steps:12}") int maxSteps` (throws `IllegalArgumentException("trip.workflow.max-steps must be positive.")` if `maxSteps < 1`).
   - Runs `for (int step = 1; step <= maxSteps; step++)`, passing `List.copyOf(history)`, `Set.copyOf(allowed)`, and `remainingSteps = maxSteps - step + 1` (so step `1` sees `12`, step `12` sees `1`).
   - Appends `WorkflowStep` to `history` **after** `validDecision(...)` passes and **before** running the specialist agent.
   - Measures specialist execution duration using `System.nanoTime()` (excludes the supervisor LLM call and is not logged when returning early on `FINISH`, `STOP`, or `AGENT_ERROR`).
   - Wraps every supervisor and specialist call in `callWithRetry(...)`: retries transient `429` / rate-limit errors up to `2` times (honoring `"try again in X.Ys"` / `"Xms"` + `500 ms` buffer, capped at `20 s`), **skips retrying** hard billing/quota errors (`no credits remaining`, `insufficient_quota`), and retries malformed JSON parse errors (`StreamReadException`, `JsonParseException`, `MismatchedInputException`) once (`250 ms`).

5. **Subtle Internal Difference: `SupervisorAgent` vs `TripAgents`**

| Aspect | `SupervisorAgent` | `TripAgents` |
| --- | --- | --- |
| Prompt charset | `StandardCharsets.UTF_8` | `StandardCharsets.UTF_8` |
| State & history format | Passes `TripChecks.partySummary(request)`, `TripChecks.compactState(state)`, and `TripChecks.compactHistory(history)` (cuts token usage for free-tier TPM limits) | Passes `TripChecks.partySummary(request)`, `TripChecks.compactState(state)`, raw `TripChecks.itineraryIssues(state)`, and `Objects.requireNonNullElse(instructions, "")` |
| Null LLM entity handling | Returns `.entity(SupervisorDecision.class)` directly; `null` is caught by `validDecision(...)` → **`INVALID_DECISION`** | Wrapped in `required(...)` (`Objects.requireNonNull(..., "Agent returned no structured result.")`) → **`AGENT_ERROR`** |
| Post-call validation | Done in `DynamicTripOrchestrator.validDecision()` | Done inside `research()`, `budget()`, `review()`; `itinerary()` defers validation to `TripChecks.itineraryIssues()` |

### Prompt Templates & Placeholder Contracts

| Bean Name | Caller | System Prompt | User Prompt | Runtime Placeholders | Structured Output |
| --- | --- | --- | --- | --- | --- |
| `supervisorClient` | `SupervisorAgent.decide()` | `prompts/supervisor.txt` | `prompts/supervisor-user.txt` | `{partySummary}`, `{state}`, `{itineraryIssues}`, `{history}`, `{allowedActions}`, `{remainingSteps}` | `SupervisorDecision` |
| `researchClient` | `TripAgents.research()` | `prompts/research.txt` | `prompts/agent-user.txt` | `{partySummary}`, `{state}`, `{itineraryIssues}`, `{instructions}` | `ResearchResult` |
| `budgetClient` | `TripAgents.budget()` | `prompts/budget.txt` | `prompts/agent-user.txt` | `{partySummary}`, `{state}`, `{itineraryIssues}`, `{instructions}` | `BudgetProposal` |
| `itineraryClient` | `TripAgents.itinerary()` | `prompts/itinerary.txt` | `prompts/agent-user.txt` | `{partySummary}`, `{state}`, `{itineraryIssues}`, `{instructions}` | `ItineraryResult` |
| `reviewClient` | `TripAgents.review()` | `prompts/review.txt` | `prompts/agent-user.txt` | `{partySummary}`, `{state}`, `{itineraryIssues}`, `{instructions}` | `ReviewResult` |

**Key rules encoded in the prompt files:**
- **`supervisor.txt` & `supervisor-user.txt`**: INR only; pick exactly one action strictly from `allowedActions`; **never choose `FINISH` unless listed in `allowedActions`** (`review` must be non-null with `valid=true` and empty `issues`); empty `itineraryIssues` alone requires running `REVIEW` first; pick `BUDGET` directly when cheaper options already exist in research; never ask `BUDGET` to calculate totals; keep reason/instructions concise; do not request exact clock start/end times from `ITINERARY`.
- **`research.txt`**: Produce cheaper and more comfortable options tailored to party type; per-room night rate, per-vehicle daily rate with `maxPassengers >= 1`, per-adult & per-child (age 5–17) food/entry rates; unique nonblank IDs; nonnegative amounts; never arbitrarily slash the same option's price on revision.
- **`budget.txt`**: Pick one `accommodationId`, one `transportId`, and a nonempty list of unique `attractionIds` strictly from the **current** research; prefer vehicles minimizing multi-vehicle splits; explain compromises concisely (2–3 sentences) without misstating nights (`numberOfDays - 1`), rooms, or party size; never calculate a final total.
- **`itinerary.txt`**: Produce exact requested day count numbered `1..N`; schedule every selected attraction **exactly once** (no additions); describe morning, afternoon, and evening **without exact clock start/end times, opening times, or travel durations**; keep activities age-appropriate; only mark a meal as included in accommodation when explicitly listed in its description; no extra paid activities.
- **`review.txt`**: Qualitative assessment of preferences, party needs, pacing, option/meal consistency, invented clock times, wrong night/room/vehicle counts, unsupported extra costs, and tradeoff clarity. **Trusts Java's `BudgetResult` totals**—does not flag food/entry totals for excluding children under age 5. If `valid=true`, `issues` must be empty.
- **`agent-user.txt`**: Appends `"All prices must be identified as unverified estimates."` to every specialist call.

### Dynamic Supervisor Loop & Allowed Actions

Before each call to `SupervisorAgent.decide(...)`, `DynamicTripOrchestrator.allowedActions(TripState)` builds an `EnumSet<NextAction>`:

| Action | Enabled When |
| --- | --- |
| `RESEARCH` | Always |
| `STOP` | Always |
| `BUDGET` | `state.research() != null` |
| `ITINERARY` | `state.budget() != null && state.budget().withinBudget()` |
| `REVIEW` | `TripChecks.itineraryIssues(state).isEmpty()` |
| `FINISH` | `TripChecks.complete(state)` is `true` |

A `SupervisorDecision` passes `validDecision(...)` **only** when:
1. `decision != null`
2. `decision.action() != null && allowed.contains(decision.action())`
3. `decision.reason() != null && !decision.reason().isBlank()`
4. `decision.instructions() != null` *(empty string `""` is allowed)*

**Step-limit boundary behavior:**
If the loop completes its final step (`step == maxSteps`) by executing a specialist action such as `REVIEW`, the loop exits and immediately checks `TripChecks.complete(state)`. If complete, the service still returns `COMPLETED` with message `"Estimated plan completed at the step limit. Prices and availability are unverified."` instead of `STEP_LIMIT_REACHED`.

**Sequential OpenAI call count per request:**
- Typical 5-step happy path (`RESEARCH → BUDGET → ITINERARY → REVIEW → FINISH`): **9 sequential LLM calls** (5 supervisor + 4 specialist).
- Shortest `STOP` path (`step 1 → STOP`): **1 LLM call**.
- Worst case with `max-steps = 12`: up to **24 sequential LLM calls** (12 supervisor + 12 specialist).

### State Invalidation Rules

`TripState` is an immutable record; updating an upstream artifact wipes all downstream artifacts so stale data can never survive a revision:

```mermaid
stateDiagram-v2
    [*] --> Started: TripState.start(request)
    Started --> Researched: withResearch() [clears budget, itinerary, review]
    Researched --> Budgeted: withBudget() [clears itinerary, review]
    Researched --> Researched: withResearch() [clears downstream]
    Budgeted --> Itineraried: withItinerary() [clears review]
    Budgeted --> Budgeted: withBudget() [clears itinerary, review]
    Budgeted --> Researched: withResearch() [clears downstream]
    Itineraried --> Reviewed: withReview()
    Itineraried --> Itineraried: withItinerary() [clears review]
    Itineraried --> Budgeted: withBudget() [clears itinerary, review]
    Itineraried --> Researched: withResearch() [clears downstream]
    Reviewed --> [*]: FINISH (if complete) / STOP
    Reviewed --> Itineraried: withItinerary() [clears review]
    Reviewed --> Budgeted: withBudget() [clears itinerary, review]
    Reviewed --> Researched: withResearch() [clears downstream]
```

| Transition Method | `request` | `research` | `budget` | `itinerary` | `review` |
| --- | --- | --- | --- | --- | --- |
| `TripState.start(request)` | set | `null` | `null` | `null` | `null` |
| `state.withResearch(result)` | kept | replaced | cleared (`null`) | cleared (`null`) | cleared (`null`) |
| `state.withBudget(result)` | kept | kept | replaced | cleared (`null`) | cleared (`null`) |
| `state.withItinerary(result)` | kept | kept | kept | replaced | cleared (`null`) |
| `state.withReview(result)` | kept | kept | kept | kept | replaced |

### Deterministic Java Guardrails & Cost Calculation

1. **Request Validation (`DynamicTripOrchestrator.validateRequest`)** — throws `ResponseStatusException(400 BAD_REQUEST)` **before** any LLM call:
   - `request != null`
   - `destination` is non-null, non-blank, length `<= 200`
   - `1 <= numberOfDays <= 14`
   - `budget != null && budget.signum() > 0`
   - `preferences == null || preferences.length() <= 4000`
   - `adults == null` (defaults to `1`, solo) or `1 <= adults <= 50`
   - `children == null` (defaults to empty) or up to `50` non-null `ChildInfo` items with `0 <= age <= 17`
   - `requestedRooms == null` (auto-calculated) or `calculateMinimumRooms(request) <= requestedRooms <= 50`
   - > **Note:** Spring Boot's default error attributes omit the exception `message` field from the JSON response unless `server.error.include-message=always` is configured (it is not set in `application.yaml`).

2. **Room & Vehicle Allocation (`TripChecks.calculateMinimumRooms` / `calculateRooms` / `calculateVehicles`)**:
   - **Adult rooms:** `ceil(adults / 2)` (2 adults per room / couple).
   - **Under-5 sharing rule:** One child with `age < 5` and `separateAccommodation == false` shares each adult room at **no extra room cost**.
   - **Additional rooms:** Children aged `5+`, children with `separateAccommodation == true`, and any overflow under-5 sharing children beyond `adultRooms` require extra rooms (`ceil(count / 2)`).
   - **Explicit override:** If `requestedRooms` is provided and `>= minimumRooms`, Java uses `requestedRooms`.
   - **Vehicles:** `ceil(totalTravelers / transport.maxPassengers)`.
   - **Paying children:** Children aged `5+` are billed child food and attraction entry rates; children under `5` are billed `0`.

3. **Research Validation (`TripChecks.validateResearch`)** — throws `IllegalArgumentException` (caught as `AGENT_ERROR`):
   - `result`, `accommodationOptions`, `transportOptions`, `attractions` must be non-null and non-empty.
   - Every option must be non-null with a nonblank ID that is **unique within its own category** (IDs are not checked for global uniqueness across categories).
   - `estimatedCostPerNight`, `estimatedCostPerDay`, `estimatedEntryCost`, `estimatedChildEntryCost`, `estimatedFoodCostPerDay`, and `estimatedChildFoodCostPerDay` must be non-null and `>= 0`.
   - Every `TransportOption` must have `maxPassengers >= 1`.
   - `assumptions` must be non-null (may be empty).
   - *Internal note:* `description`, `name`, and `area` text fields are **not** checked for blankness in Java.

4. **Budget Validation & Calculation (`TripAgents.budget`)** — throws `IllegalArgumentException` / `NullPointerException` (caught as `AGENT_ERROR`):
   - `state.research()` and `state.request().budget()` must be non-null; `numberOfDays >= 1`.
   - `proposal.attractionIds()` must be non-null, non-empty, contain no null/blank IDs, and contain no duplicates.
   - `accommodationId`, `transportId`, and every `attractionId` must exist in the **current** `state.research()` (a `null` ID fails lookup and throws `"Unknown ... ID: null"`).
   - Exact `BigDecimal` calculation:
     ```text
     nights            = numberOfDays - 1   (a 1-day trip bills 0 nights!)
     rooms             = TripChecks.calculateRooms(request)
     vehicles          = ceil(totalTravelers / selectedTransport.maxPassengers)
     payingChildren    = count(child.age >= 5)
     accommodationCost = selectedAccommodation.estimatedCostPerNight * rooms * nights
     transportCost     = selectedTransport.estimatedCostPerDay * vehicles * numberOfDays
     foodCost          = (research.estimatedFoodCostPerDay * adults
                          + research.estimatedChildFoodCostPerDay * payingChildren) * numberOfDays
     activityCost      = sum(attraction.estimatedEntryCost * adults
                          + attraction.estimatedChildEntryCost * payingChildren)
     totalCost         = accommodationCost + transportCost + foodCost + activityCost
     withinBudget      = totalCost.compareTo(request.budget()) <= 0
     ```

4. **Itinerary Validation (`TripChecks.itineraryIssues`)** — **non-throwing!**
   - Even when issues exist, `state.withItinerary(...)` stores the itinerary so the supervisor sees the exact `itineraryIssues` list on the next turn. `REVIEW` remains disabled in `allowedActions` until `itineraryIssues(state)` is empty.
   - Checks performed (returns immutable `List<String>`):
     1. `state.budget() != null` *(returns early if missing)*
     2. `state.budget().withinBudget()` is `true`
     3. `state.itinerary() != null && state.itinerary().days() != null` *(returns early if missing)*
     4. `days.size() == request.numberOfDays()`
     5. Each day is non-null, has unique `day` number in `1..numberOfDays`, and nonblank `morning`, `afternoon`, and `evening`
     6. Each day's `attractionIds` list is non-null *(may be empty `[]` for a relaxed/free day)*; IDs across all days are nonblank and unique
     7. `budget.proposal() != null && budget.proposal().attractionIds() != null` *(returns early if missing)*; the set of scheduled attraction IDs **equals** the set of budgeted attraction IDs

5. **Review Validation (`TripAgents.review`)** — throws `IllegalArgumentException` (caught as `AGENT_ERROR`):
   - `issues != null`
   - `recommendations != null`
   - `summary != null && !summary.isBlank()`
   - If `valid == true`, `issues` **must be empty** (`"An approved review cannot contain unresolved issues."`)

6. **Completion Predicate (`TripChecks.complete`)**:
   - Returns `true` only when all 8 conditions hold: `research != null`, `budget != null`, `budget.withinBudget()`, `itineraryIssues(state).isEmpty()`, `review != null`, `review.valid()`, `review.issues() != null`, `review.issues().isEmpty()`.

### Workflow Statuses, Messages & Execution Trace Behavior

| `WorkflowStatus` | HTTP | Exact `message` Returned | Failing Step in `executionTrace`? |
| --- | --- | --- | --- |
| `COMPLETED` *(via `FINISH`)* | `200` | `"Estimated plan completed and reviewed. Prices and availability are unverified."` | Yes (`FINISH` step included) |
| `COMPLETED` *(at step limit)* | `200` | `"Estimated plan completed at the step limit. Prices and availability are unverified."` | Yes (final specialist step included) |
| `STOPPED` | `200` | `decision.reason()` (from Supervisor LLM) | Yes (`STOP` step included) |
| `STEP_LIMIT_REACHED` | `200` | `"No approved plan was completed within the step limit."` | Yes (all `maxSteps` steps included) |
| `INVALID_DECISION` | `200` | `"The supervisor returned an invalid or unavailable action."` | **No** (rejected before `history.add`) |
| `SUPERVISOR_ERROR` | `200` | `"The supervisor call or output conversion failed."` | **No** (failed before `history.add`) |
| `AGENT_ERROR` | `200` | `"The selected agent failed or returned invalid data."` | **Yes** (supervisor decision added before specialist ran) |

### Logging & Observability

`logging.level.com.amsidh.mvc` defaults to `INFO`. `DynamicTripOrchestrator` emits the following log events:
- `INFO`: `Workflow started: destination=..., days=..., budget=...`
- `INFO`: `Step <N>: action=..., reason=..., instructions=...`
- `INFO`: Specialist summaries (`Research generated: ...`, `Java-calculated total=..., maximum=..., withinBudget=...`, `Itinerary validation issues: ...`, `Review valid=..., issues=...`)
- `INFO`: `Step <N> completed in <ms> ms` *(specialist call time only)*
- `INFO`: `Workflow ended: status=...`
- `WARN`: `Invalid supervisor decision at step <N>: ...`
- `ERROR`: `Supervisor failed at step <N>` (with exception stack trace)
- `ERROR`: `Action <ACTION> failed at step <N>` (with exception stack trace)

---

## 3. Configuration Reference

All defaults live in [src/main/resources/application.yaml](src/main/resources/application.yaml):

| Property | Default / Value | Description |
| --- | --- | --- |
| `server.port` | `8081` | HTTP server port |
| `server.servlet.context-path` | `/app/api/v1` | Base servlet context path for all endpoints |
| `spring.application.name` | `dynamic-trip-planner` | Spring application name |
| `spring.ai.openai.base-url` | `${SPRING_AI_OPENAI_BASE_URL}` | **Required** OpenAI-compatible base URL including `/v1` (e.g. `https://api.groq.com/openai/v1` or `https://api.openai.com/v1`) |
| `spring.ai.openai.api-key` | `${OPENAI_API_KEY}` | **Required** API key for the configured LLM provider |
| `spring.ai.openai.chat.model` | `${SPRING_AI_OPENAI_CHAT_MODEL}` | **Required** chat model ID shared by all 5 `ChatClient` beans (e.g. `openai/gpt-oss-120b` on Groq) |
| `trip.workflow.max-steps` | `12` | Positive integer bounding total supervisor decisions (including `FINISH`/`STOP`) |
| `trip.agents.<name>.system-prompt` | `classpath:prompts/<name>.txt` | System prompt for `research`, `budget`, `itinerary`, `review`, `supervisor` |
| `trip.agents.<name>.user-prompt` | `classpath:prompts/agent-user.txt` *(or `supervisor-user.txt`)* | User prompt template resource |
| `springdoc.api-docs.path` | `/v3/api-docs` | OpenAPI 3.1 JSON endpoint path (relative to context path) |
| `scalar.enabled` | `true` | Enables Scalar API Reference UI |
| `scalar.path` | `/scalar` | Scalar UI path (relative to context path) |
| `logging.level.com.amsidh.mvc` | `INFO` | Application package log level |

**Override examples:**
- Environment variables: `SERVER_PORT=9090`, `TRIP_WORKFLOW_MAX_STEPS=10`, `SPRING_AI_OPENAI_CHAT_MODEL=gpt-4.1`
- CLI flags: `--server.port=8082 --trip.workflow.max-steps=10`
- Optional error message exposure (if you want `400` JSON bodies to include the validation message): `--server.error.include-message=always`

---

## 4. API Reference & Complete Data Contracts

### Endpoint Summary

| Method | Full URL | Description |
| --- | --- | --- |
| `POST` | `http://localhost:8081/app/api/v1/trips/plan` | Run the dynamic multi-agent trip planning workflow |
| `GET` | `http://localhost:8081/app/api/v1/v3/api-docs` | OpenAPI 3.1.0 specification (JSON) |
| `GET` | `http://localhost:8081/app/api/v1/scalar` | Interactive Scalar API Reference UI (HTML) |
| `GET` | `http://localhost:8081/app/api/v1/scalar/scalar.js` | Scalar JS bundle served by WebMVC |

### Top-Level Request & Response DTOs

#### `TripRequest`
| Field | Java Type | Validation Rules |
| --- | --- | --- |
| `destination` | `String` | Required, nonblank, length `<= 200` |
| `numberOfDays` | `int` | Required, `1` to `14` inclusive |
| `budget` | `BigDecimal` | Required, strictly `> 0` (INR, total for entire party) |
| `preferences` | `String` | Optional; if non-null, length `<= 4000` |
| `adults` | `Integer` | Optional (defaults to `1`, solo); `1` to `50` inclusive |
| `children` | `List<ChildInfo>` | Optional (defaults to empty); max `50` entries, each `age` `0..17` + `separateAccommodation` flag |
| `requestedRooms` | `Integer` | Optional; if provided, must be `>= calculateMinimumRooms(request)` and `<= 50` |

#### `TripResponse`
| Field | Java Type | Description |
| --- | --- | --- |
| `status` | `WorkflowStatus` | Final workflow outcome enum |
| `message` | `String` | Human-readable outcome summary |
| `state` | `TripState` | Snapshot `{ request, research, budget, itinerary, review }` (downstream fields may be `null` if stopped/errored early) |
| `executionTrace` | `List<WorkflowStep>` | Immutable ordered list of accepted supervisor decisions |

### Nested DTOs & Enums

| Record / Enum | Fields (`name: type`) |
| --- | --- |
| `TripState` | `request: TripRequest`, `research: ResearchResult`, `budget: BudgetResult`, `itinerary: ItineraryResult`, `review: ReviewResult` |
| `ChildInfo` | `age: int`, `separateAccommodation: boolean` |
| `TripType` *(enum)* | `SOLO`, `COUPLE`, `FAMILY`, `GROUP` *(derived automatically from `adults` and `children`)* |
| `ResearchResult` | `accommodationOptions: List<AccommodationOption>`, `transportOptions: List<TransportOption>`, `attractions: List<AttractionOption>`, `estimatedFoodCostPerDay: BigDecimal`, `estimatedChildFoodCostPerDay: BigDecimal`, `assumptions: List<String>` |
| `AccommodationOption` | `id: String`, `description: String`, `estimatedCostPerNight: BigDecimal` *(per room)* |
| `TransportOption` | `id: String`, `description: String`, `estimatedCostPerDay: BigDecimal` *(per vehicle)*, `maxPassengers: int` |
| `AttractionOption` | `id: String`, `name: String`, `area: String`, `estimatedEntryCost: BigDecimal` *(per adult)*, `estimatedChildEntryCost: BigDecimal` *(per child age 5–17)* |
| `BudgetProposal` | `accommodationId: String`, `transportId: String`, `attractionIds: List<String>`, `explanation: String` |
| `BudgetResult` | `proposal: BudgetProposal`, `rooms: int`, `vehicles: int`, `accommodationCost: BigDecimal`, `transportCost: BigDecimal`, `foodCost: BigDecimal`, `activityCost: BigDecimal`, `totalCost: BigDecimal`, `withinBudget: boolean` |
| `ItineraryResult` | `days: List<DayPlan>`, `explanation: String` |
| `DayPlan` | `day: int`, `attractionIds: List<String>`, `morning: String`, `afternoon: String`, `evening: String` |
| `ReviewResult` | `valid: boolean`, `issues: List<String>`, `recommendations: List<String>`, `summary: String` |
| `SupervisorDecision` | `action: NextAction`, `reason: String`, `instructions: String` |
| `WorkflowStep` | `step: int`, `action: NextAction`, `reason: String`, `instructions: String` |
| `NextAction` *(enum)* | `RESEARCH`, `BUDGET`, `ITINERARY`, `REVIEW`, `FINISH`, `STOP` |
| `WorkflowStatus` *(enum)* | `COMPLETED`, `STOPPED`, `STEP_LIMIT_REACHED`, `INVALID_DECISION`, `SUPERVISOR_ERROR`, `AGENT_ERROR` |

---

## 5. OpenAPI & Scalar Documentation

Scalar UI is auto-configured by `springdoc-openapi-starter-webmvc-scalar:3.3.0`:

- **Scalar UI**: `http://localhost:8081/app/api/v1/scalar`
- **OpenAPI 3.1 JSON**: `http://localhost:8081/app/api/v1/v3/api-docs`

**Important details:**
- OpenAPI metadata (`"Dynamic Trip Planner API"`, version `"0.0.1-SNAPSHOT"`) and example `TripRequest`/`ChildInfo` fields are configured in `OpenApiConfiguration`, `TripController`, `TripRequest`, and `ChildInfo`.
- `pom.xml` pins `io.swagger.core.v3:swagger-annotations:3.0.0` and excludes `swagger-annotations-jakarta` from `spring-ai-starter-model-openai` to prevent a `NoSuchMethodError: Schema.$dynamicRef()` classpath conflict with `springdoc 3.3.0`'s `swagger-core:3.0.0`.
- Do **not** append a trailing slash: `/app/api/v1/scalar/` returns `404 Not Found` because Spring MVC does not match trailing slashes by default.
- Springdoc automatically registers `org.springdoc.scalar.ScalarDisableAutoConfiguration` to exclude Scalar's standalone `ScalarWebMvcAutoConfiguration`, so only Springdoc's controller handles `/scalar`.

---

## 6. Local Setup on Windows

### Prerequisites
- **JDK 21** (e.g., Eclipse Temurin 21 or Oracle JDK 21)
- **Apache Maven 3.9+**
- Valid **OpenAI API key** (`OPENAI_API_KEY`)
- Outbound internet access to `api.openai.com` (and Maven Central on first build)

### Step 1: Verify Java & Maven (PowerShell)
```powershell
java -version
mvn -version
```
Confirm `JAVA_HOME` points to your JDK 21 folder (e.g., `C:\Users\<you>\jdks\jdk21`) and both `%JAVA_HOME%\bin` and Maven's `bin` directory are on `PATH`.

### Step 2: Configure LLM Environment Variables (Required)
`application.yaml` requires all three environment variables (no defaults):

- **Groq (verified working, free tier available):**
  ```powershell
  $env:SPRING_AI_OPENAI_BASE_URL = "https://api.groq.com/openai/v1"
  $env:OPENAI_API_KEY = "<your-groq-api-key>"
  $env:SPRING_AI_OPENAI_CHAT_MODEL = "openai/gpt-oss-120b"
  ```
- **OpenAI:**
  ```powershell
  $env:SPRING_AI_OPENAI_BASE_URL = "https://api.openai.com/v1"
  $env:OPENAI_API_KEY = "sk-your-openai-api-key"
  $env:SPRING_AI_OPENAI_CHAT_MODEL = "gpt-4.1-mini"
  ```
- **IntelliJ Run Configuration (semicolon-separated):**
  ```text
  SPRING_AI_OPENAI_BASE_URL=https://api.groq.com/openai/v1;OPENAI_API_KEY=<your-groq-api-key>;SPRING_AI_OPENAI_CHAT_MODEL=openai/gpt-oss-120b
  ```
- **Persistent User Environment Variable (Windows `cmd` / PowerShell):**
  ```powershell
  setx SPRING_AI_OPENAI_BASE_URL "https://api.groq.com/openai/v1"
  setx OPENAI_API_KEY "<your-api-key>"
  setx SPRING_AI_OPENAI_CHAT_MODEL "openai/gpt-oss-120b"
  ```
  *(Open a new terminal window after running `setx`. Never commit API keys to Git.)*

### Step 3: Build the Project
From `C:\Users\amsid\projects\java_projects\dynamic-multi-agent`:
```powershell
mvn clean package
```
This produces `target\dynamic-trip-planner-0.0.1-SNAPSHOT.jar` (~141 MB fat JAR).

### Step 4: Run the Service
With Maven:
```powershell
mvn spring-boot:run
```
Or from the packaged JAR:
```powershell
java -jar target\dynamic-trip-planner-0.0.1-SNAPSHOT.jar
```
With runtime overrides (optional):
```powershell
java -jar target\dynamic-trip-planner-0.0.1-SNAPSHOT.jar --server.port=8082 --trip.workflow.max-steps=10 --server.error.include-message=always
```

### Step 5: Verify & Test from Windows PowerShell
Check OpenAPI docs:
```powershell
Invoke-RestMethod -Uri "http://localhost:8081/app/api/v1/v3/api-docs"
```
Open **`http://localhost:8081/app/api/v1/scalar`** in your browser, or send a sample trip request directly:
```powershell
$body = @{
  destination  = "Jaipur"
  numberOfDays = 3
  budget       = 18000
  preferences  = "Heritage sites, relaxed pace, vegetarian food, mid-range comfort"
} | ConvertTo-Json

Invoke-RestMethod `
  -Method Post `
  -Uri "http://localhost:8081/app/api/v1/trips/plan" `
  -ContentType "application/json" `
  -TimeoutSec 120 `
  -Body $body | ConvertTo-Json -Depth 10
```

### Step 6: Stop the Service
Press `Ctrl + C` in the terminal running the service.

---

## 7. Docker Desktop Setup on Windows

> **Note:** The repository does **not** currently include a `Dockerfile`, `.dockerignore`, or `docker-compose.yml`. Create the files below in the project root (`dynamic-multi-agent\`) before running Docker commands.

### Step 1: Install & Start Docker Desktop
1. Install **Docker Desktop for Windows**.
2. Enable **WSL 2**: **Settings → General → Use the WSL 2 based engine**.
3. Wait until the engine status shows **Running**, then verify in PowerShell:
   ```powershell
   docker --version
   docker compose version
   ```

### Step 2: Create `Dockerfile` and `.dockerignore`
Create **`Dockerfile`** in the project root:
```dockerfile
# Stage 1: Build fat JAR with Maven & JDK 21
FROM maven:3.9.9-eclipse-temurin-21 AS build
WORKDIR /app
COPY pom.xml .
RUN mvn -q -B dependency:go-offline
COPY src ./src
RUN mvn -q -B clean package -DskipTests

# Stage 2: Lightweight runtime image
FROM eclipse-temurin:21-jre
WORKDIR /app
COPY --from=build /app/target/dynamic-trip-planner-0.0.1-SNAPSHOT.jar app.jar
EXPOSE 8081
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
```

Create **`.dockerignore`** in the project root (keeps build context small and fast):
```text
target
.idea
.vscode
.git
.env
postman
README.md
```

### Step 3: Build & Run with `docker` (PowerShell)
Build the image:
```powershell
docker build -t dynamic-trip-planner:latest .
```
Run the container (injecting the 3 required LLM env vars at runtime):
```powershell
docker run --rm --name dynamic-trip-planner `
  -p 8081:8081 `
  -e SPRING_AI_OPENAI_BASE_URL="https://api.groq.com/openai/v1" `
  -e OPENAI_API_KEY="<your-groq-api-key>" `
  -e SPRING_AI_OPENAI_CHAT_MODEL="openai/gpt-oss-120b" `
  dynamic-trip-planner:latest
```
Verify & manage:
- Scalar UI: `http://localhost:8081/app/api/v1/scalar`
- OpenAPI JSON: `http://localhost:8081/app/api/v1/v3/api-docs`
- Follow logs: `docker logs -f dynamic-trip-planner`
- Stop container: `docker stop dynamic-trip-planner` (or `Ctrl + C` if attached)

### Step 4: (Optional) Run with Docker Compose
Create **`.env`** in the project root (never commit to Git):
```env
SPRING_AI_OPENAI_BASE_URL=https://api.groq.com/openai/v1
OPENAI_API_KEY=<your-groq-api-key>
SPRING_AI_OPENAI_CHAT_MODEL=openai/gpt-oss-120b
```
Create **`docker-compose.yml`** in the project root:
```yaml
services:
  dynamic-trip-planner:
    build: .
    image: dynamic-trip-planner:latest
    container_name: dynamic-trip-planner
    ports:
      - "8081:8081"
    environment:
      SPRING_AI_OPENAI_BASE_URL: ${SPRING_AI_OPENAI_BASE_URL}
      OPENAI_API_KEY: ${OPENAI_API_KEY}
      SPRING_AI_OPENAI_CHAT_MODEL: ${SPRING_AI_OPENAI_CHAT_MODEL}
      TRIP_WORKFLOW_MAX_STEPS: 12
    restart: unless-stopped
```
Start, inspect, and stop:
```powershell
docker compose up --build -d
docker compose logs -f
docker compose down
```

### Windows Docker Desktop Tips
- **Never bake `OPENAI_API_KEY`** into the `Dockerfile` using `ENV` or `ARG`; always inject it at runtime via `-e` or `.env`.
- **Corporate VPN / Proxy**: Configure proxies in **Docker Desktop → Settings → Resources → Proxies** if Maven Central or OpenAI API calls time out inside the container.
- **Port `8081` conflict**: Map another host port such as `-p 8082:8081` and call `http://localhost:8082/app/api/v1/...`.
- **Container memory**: Leave Docker Desktop with at least 2–4 GB RAM available for Maven builds.

---

## 8. Postman Collection (Sample Requests & Expected Responses)

A ready-to-import Postman Collection v2.1.0 is included at:
- **[postman/dynamic-trip-planner.postman_collection.json](postman/dynamic-trip-planner.postman_collection.json)**

> **Note:** Because trip plans are generated by OpenAI, IDs, descriptions, prices, and step traces in saved `POST /trips/plan` responses are **illustrative** snapshots matching the exact Java DTO schemas. Validation errors (`400 Bad Request`), OpenAPI JSON, and Scalar HTML match actual service output.

### Import Instructions
1. Open **Postman**.
2. Click **Import** → select `postman/dynamic-trip-planner.postman_collection.json`.
3. Open **Dynamic Trip Planner API** → **Variables** tab → confirm `baseUrl` is `http://localhost:8081/app/api/v1`.
4. Increase Postman's **Request timeout** (Settings → General → `120000` ms) because a full multi-agent run makes 9+ sequential OpenAI calls.
5. Expand any request to view its saved **Example Response**, or click **Send** against your running service.

### Included Requests

13 requests across 3 folders:

| Folder | Request Name | Method & Path | Saved Expected Response |
| --- | --- | --- | --- |
| Trip Planning - Valid Scenarios | `1. Solo 3-Day Jaipur (Backward-Compatible 4-Field Payload)` | `POST {{baseUrl}}/trips/plan` | `200 OK` (`COMPLETED`, `rooms=1`, `vehicles=1`, `total=14250`) |
| Trip Planning - Valid Scenarios | `2. Family 3-Day Goa (Couple + 4y Sharing -> 1 Room)` | `POST {{baseUrl}}/trips/plan` | `200 OK` (`COMPLETED`, `rooms=1`, `vehicles=1`, `total=17500`) |
| Trip Planning - Valid Scenarios | `3. Family 3-Day Jaipur (Couple + 4y Sharing + 8y Paying -> 2 Rooms)` | `POST {{baseUrl}}/trips/plan` | `200 OK` (`COMPLETED`, `rooms=2`, `vehicles=1`, `total=24900`) |
| Trip Planning - Valid Scenarios | `4. Family 3-Day Goa (4y with separateAccommodation=true -> 2 Rooms)` | `POST {{baseUrl}}/trips/plan` | — (live run: verifies `rooms=2`, `payingChildren=0`) |
| Trip Planning - Valid Scenarios | `5. Group 3-Day Jaipur (5 Adults -> 3 Rooms, 2 Sedans)` | `POST {{baseUrl}}/trips/plan` | `200 OK` (`COMPLETED`, `rooms=3`, `vehicles=2`, `total=41500`) |
| Trip Planning - Valid Scenarios | `6. 1-Day Rishikesh Day Trip (0 Nights)` | `POST {{baseUrl}}/trips/plan` | — (live run: verifies `accommodationCost=0`) |
| Trip Planning - Valid Scenarios | `7. Unrealistic Budget Trip (STOPPED)` | `POST {{baseUrl}}/trips/plan` | — (live run: verifies `STOPPED`) |
| Trip Planning - Validation Errors (400) | `Invalid - Zero Days` | `POST {{baseUrl}}/trips/plan` | `400 Bad Request` |
| Trip Planning - Validation Errors (400) | `Invalid - Negative Budget` | `POST {{baseUrl}}/trips/plan` | `400 Bad Request` |
| Trip Planning - Validation Errors (400) | `Invalid - Child Age Out of Range` | `POST {{baseUrl}}/trips/plan` | `400 Bad Request` |
| Trip Planning - Validation Errors (400) | `Invalid - requestedRooms Below Minimum` | `POST {{baseUrl}}/trips/plan` | `400 Bad Request` |
| API Documentation | `Get OpenAPI 3.1 Spec (JSON)` | `GET {{baseUrl}}/v3/api-docs` | OpenAPI `3.1.0` JSON (`Dynamic Trip Planner API`) |
| API Documentation | `Get Scalar API Reference (HTML)` | `GET {{baseUrl}}/scalar` | Scalar UI HTML |

### Inline Sample Requests & Expected Responses

#### Sample 1: Standard Trip Request (`COMPLETED`)
**Request:** `POST http://localhost:8081/app/api/v1/trips/plan`
```json
{
  "destination": "Jaipur",
  "numberOfDays": 3,
  "budget": 18000,
  "preferences": "Heritage sites, relaxed pace, vegetarian food, mid-range comfort"
}
```
**Expected Response (`200 OK` — illustrative):**
```json
{
  "status": "COMPLETED",
  "message": "Estimated plan completed and reviewed. Prices and availability are unverified.",
  "state": {
    "request": {
      "destination": "Jaipur",
      "numberOfDays": 3,
      "budget": 18000,
      "preferences": "Heritage sites, relaxed pace, vegetarian food, mid-range comfort",
      "adults": null,
      "children": null,
      "requestedRooms": null
    },
    "research": {
      "accommodationOptions": [
        { "id": "ACC-1", "description": "Budget guesthouse near Bani Park (unverified estimate)", "estimatedCostPerNight": 1800 },
        { "id": "ACC-2", "description": "Mid-range heritage haveli near MI Road (unverified estimate)", "estimatedCostPerNight": 3500 }
      ],
      "transportOptions": [
        { "id": "TRN-1", "description": "Auto-rickshaws and metro pass (unverified estimate)", "estimatedCostPerDay": 600, "maxPassengers": 3 },
        { "id": "TRN-2", "description": "Private AC cab for full-day city travel (unverified estimate)", "estimatedCostPerDay": 2000, "maxPassengers": 4 }
      ],
      "attractions": [
        { "id": "ATT-1", "name": "Amber Fort", "area": "Amer", "estimatedEntryCost": 100, "estimatedChildEntryCost": 50 },
        { "id": "ATT-2", "name": "Hawa Mahal", "area": "Old City", "estimatedEntryCost": 50, "estimatedChildEntryCost": 25 },
        { "id": "ATT-3", "name": "City Palace", "area": "Old City", "estimatedEntryCost": 300, "estimatedChildEntryCost": 150 },
        { "id": "ATT-4", "name": "Jantar Mantar", "area": "Old City", "estimatedEntryCost": 50, "estimatedChildEntryCost": 25 },
        { "id": "ATT-5", "name": "Nahargarh Fort", "area": "Aravalli Hills", "estimatedEntryCost": 50, "estimatedChildEntryCost": 25 }
      ],
      "estimatedFoodCostPerDay": 900,
      "estimatedChildFoodCostPerDay": 450,
      "assumptions": [
        "All prices are unverified INR estimates for a single traveler.",
        "Intercity travel to and from Jaipur is excluded."
      ]
    },
    "budget": {
      "proposal": {
        "accommodationId": "ACC-2",
        "transportId": "TRN-2",
        "attractionIds": ["ATT-1", "ATT-2", "ATT-3", "ATT-4", "ATT-5"],
        "explanation": "Selected mid-range heritage stay and private AC cab within INR 18000."
      },
      "rooms": 1,
      "vehicles": 1,
      "accommodationCost": 7000,
      "transportCost": 6000,
      "foodCost": 2700,
      "activityCost": 550,
      "totalCost": 16250,
      "withinBudget": true
    },
    "itinerary": {
      "days": [
        { "day": 1, "attractionIds": ["ATT-2", "ATT-3", "ATT-4"], "morning": "Visit Hawa Mahal...", "afternoon": "Explore City Palace...", "evening": "Visit Jantar Mantar..." },
        { "day": 2, "attractionIds": ["ATT-1", "ATT-5"], "morning": "Head to Amber Fort...", "afternoon": "Relaxed lunch...", "evening": "Sunset views at Nahargarh Fort..." },
        { "day": 3, "attractionIds": [], "morning": "Leisurely breakfast...", "afternoon": "Check out and local cafe...", "evening": "Prepare for departure." }
      ],
      "explanation": "Groups nearby attractions and keeps Day 3 relaxed."
    },
    "review": {
      "valid": true,
      "issues": [],
      "recommendations": ["Confirm current ticket rates and opening days before travel."],
      "summary": "Plan aligns with preferences and INR 18000 budget (Java total: INR 16250). Prices are unverified."
    }
  },
  "executionTrace": [
    { "step": 1, "action": "RESEARCH", "reason": "No research options exist yet.", "instructions": "Provide Jaipur options in INR." },
    { "step": 2, "action": "BUDGET", "reason": "Research is available.", "instructions": "Select options matching mid-range comfort within INR 18000." },
    { "step": 3, "action": "ITINERARY", "reason": "Budget is within limit.", "instructions": "Create a relaxed 3-day schedule." },
    { "step": 4, "action": "REVIEW", "reason": "Itinerary passed Java checks.", "instructions": "Review preferences and pacing." },
    { "step": 5, "action": "FINISH", "reason": "Review approved with no unresolved issues.", "instructions": "Return the completed plan." }
  ]
}
```

#### Sample 2: Infeasible Budget (`STOPPED`)
**Request:** `POST http://localhost:8081/app/api/v1/trips/plan`
```json
{
  "destination": "Mumbai",
  "numberOfDays": 5,
  "budget": 500,
  "preferences": "Private hotel room, AC cab, fine dining, major paid attractions"
}
```
**Expected Response (`200 OK` — illustrative):**
```json
{
  "status": "STOPPED",
  "message": "Budget of INR 500 cannot reasonably cover 4 nights of accommodation, 5 days of transport, and daily food in Mumbai.",
  "state": {
    "request": { "destination": "Mumbai", "numberOfDays": 5, "budget": 500, "preferences": "Private hotel room, AC cab, fine dining, major paid attractions" },
    "research": { "...": "see Postman collection for full payload" },
    "budget": { "totalCost": 10450, "withinBudget": false, "...": "..." },
    "itinerary": null,
    "review": null
  },
  "executionTrace": [
    { "step": 1, "action": "RESEARCH", "reason": "Need baseline Mumbai cost options.", "instructions": "Find lowest plausible estimates." },
    { "step": 2, "action": "BUDGET", "reason": "Evaluate cheapest research options.", "instructions": "Pick lowest-cost options to check feasibility." },
    { "step": 3, "action": "STOP", "reason": "Budget of INR 500 cannot reasonably cover 4 nights of accommodation, 5 days of transport, and daily food in Mumbai.", "instructions": "Terminate workflow without an approved plan." }
  ]
}
```

#### Sample 3: Validation Failure (`400 Bad Request`)
**Request:** `POST http://localhost:8081/app/api/v1/trips/plan`
```json
{
  "destination": "Jaipur",
  "numberOfDays": 0,
  "budget": 10000,
  "preferences": "Sightseeing"
}
```
**Expected Response (`400 Bad Request`):**
```json
{
  "timestamp": "2026-12-20T19:45:00.000Z",
  "status": 400,
  "error": "Bad Request",
  "path": "/app/api/v1/trips/plan"
}
```
*(No OpenAI calls are made when validation fails. Full payloads for Goa budget re-selection, Rishikesh 1-day/0-night trip, and Kochi review-revision loop are inside the Postman collection.)*

#### Sample 4: Family Trip (Couple + Under-5 Sharing Child + Older Child)
**Request:** `POST http://localhost:8081/app/api/v1/trips/plan`
```json
{
  "destination": "Jaipur",
  "numberOfDays": 3,
  "budget": 35000,
  "preferences": "Kid-friendly heritage sites, relaxed pace, vegetarian food, mid-range comfort",
  "adults": 2,
  "children": [
    { "age": 4, "separateAccommodation": false },
    { "age": 8, "separateAccommodation": false }
  ]
}
```
Java computes `tripType=FAMILY`, `rooms=2` (couple + age-4 shares room 1; age-8 needs room 2), `payingChildren=1` (age 8), `nights=2`, and `vehicles=ceil(4 / transport.maxPassengers)`.

---

## 9. Troubleshooting & Operational Notes

| Symptom | Cause | Resolution |
| --- | --- | --- |
| Startup fails on `SPRING_AI_OPENAI_BASE_URL`, `OPENAI_API_KEY`, or `SPRING_AI_OPENAI_CHAT_MODEL` | Required environment variable is unset | Set all three in shell, IntelliJ env vars, `.env`, or Docker `-e` before launching. |
| Startup fails on `AgentProperties` | Missing, unreadable, or blank prompt `.txt` file under `trip.agents.*` | Verify every `system-prompt` and `user-prompt` path in `application.yaml` exists and is non-blank UTF-8. |
| `404 Not Found` on `/app/api/v1/scalar/` | Spring MVC does not match trailing slashes by default | Open `http://localhost:8081/app/api/v1/scalar` (no trailing slash). |
| `200 OK` with `status: SUPERVISOR_ERROR` | Invalid/expired API key, network/proxy block, rate limit, or JSON conversion error on `SupervisorDecision` | Check logs for `Supervisor failed at step <N>` stack trace. |
| `200 OK` with `status: INVALID_DECISION` | Supervisor returned `null`, blank `reason`, `null` `instructions`, or action outside `allowedActions` | Check `WARN` log for `Invalid supervisor decision at step <N>`. |
| `200 OK` with `status: AGENT_ERROR` | Specialist LLM call failed, returned `null`, or violated Java checks (unknown/duplicate ID, negative cost, `valid=true` with non-empty issues) | Check `ERROR` log for `Action <ACTION> failed at step <N>`. |
| `200 OK` with `status: STEP_LIMIT_REACHED` | Workflow exhausted `trip.workflow.max-steps` without completing review | Inspect `executionTrace` in response; adjust prompt guidance or raise `trip.workflow.max-steps`. |
| `400 Bad Request` on `/trips/plan` | Failed `validateRequest` (`destination`, `numberOfDays` not `1..14`, `budget <= 0`, `preferences > 4000`) | Fix payload; zero OpenAI tokens were used. Pass `--server.error.include-message=always` if you want the error message in JSON. |
| High latency (tens of seconds) | Synchronous sequential LLM orchestration (9 calls typical, up to 24 at `max-steps=12`) | Expected behavior; configure HTTP client / Postman timeouts accordingly. |
| Production hardening | No auth, no Actuator, OpenAPI/Scalar enabled by default | Add Spring Security, Actuator, explicit HTTP timeouts/retries, and set `springdoc.api-docs.enabled=false` + `scalar.enabled=false` if docs should stay private. |
