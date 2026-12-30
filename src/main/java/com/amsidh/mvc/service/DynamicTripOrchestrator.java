package com.amsidh.mvc.service;

import com.amsidh.mvc.dto.*;
import com.amsidh.mvc.util.TripChecks;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.springframework.http.HttpStatus.BAD_REQUEST;

@Service
public class DynamicTripOrchestrator {

    private static final Logger log =
            LoggerFactory.getLogger(DynamicTripOrchestrator.class);
    private static final int MAX_TRANSIENT_RETRIES = 2;
    private static final int MAX_CONSECUTIVE_NO_PROGRESS_REPEATS = 3;
    private static final long DEFAULT_RATE_LIMIT_WAIT_MS = 2_000L;
    private static final long MAX_RATE_LIMIT_WAIT_MS = 20_000L;
    private static final long TRANSIENT_BASE_BACKOFF_MS = 250L;
    private static final long TRANSIENT_JITTER_MS = 150L;
    private static final long JSON_RETRY_BASE_MS = 150L;
    private static final Duration DEFAULT_WORKFLOW_TIMEOUT = Duration.ofSeconds(180);
    private static final Duration DEFAULT_STEP_TIMEOUT = Duration.ofSeconds(60);

    // Virtual threads are lightweight daemon threads with zero idle pool overhead.
    private static final ExecutorService DEFAULT_EXECUTOR = Executors.newThreadPerTaskExecutor(
            Thread.ofVirtual().name("trip-agent-default-", 0).factory()
    );

    private static final Pattern RETRY_AFTER_MIN_SEC =
            Pattern.compile("try again in\\s+(\\d+)m(?!s)(?:\\s*(\\d+(?:\\.\\d+)?)s\\b)?", Pattern.CASE_INSENSITIVE);
    private static final Pattern RETRY_AFTER_SECONDS =
            Pattern.compile("try again in\\s+(\\d+(?:\\.\\d+)?)s\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern RETRY_AFTER_MS =
            Pattern.compile("try again in\\s+(\\d+(?:\\.\\d+)?)ms\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern HTTP_429_STATUS =
            Pattern.compile("(?:^|\\bHTTP\\s*)429\\s*:", Pattern.CASE_INSENSITIVE);
    private static final Pattern HTTP_5XX_STATUS =
            Pattern.compile("(?:^|\\bHTTP\\s*)(?:500|502|503|504)(?=\\s*:|\\b)", Pattern.CASE_INSENSITIVE);
    private static final Pattern HTTP_4XX_NON_RETRYABLE =
            Pattern.compile("(?:^|\\bHTTP\\s*)(?:400|401|403|404|405|422)(?=\\s*:|\\b)", Pattern.CASE_INSENSITIVE);
    private static final Pattern WHITESPACE = Pattern.compile("\\s+");

    private final SupervisorAgent supervisor;
    private final TripAgents agents;
    private final int maxSteps;
    private final boolean includeExecutionTrace;
    private final boolean fastPathRouting;
    private final long workflowTimeoutNanos;
    private final long stepTimeoutNanos;
    private final ExecutorService executor;

    public DynamicTripOrchestrator(
            SupervisorAgent supervisor,
            TripAgents agents,
            int maxSteps
    ) {
        this(supervisor, agents, maxSteps, true, false, DEFAULT_WORKFLOW_TIMEOUT, DEFAULT_STEP_TIMEOUT, DEFAULT_EXECUTOR);
    }

    public DynamicTripOrchestrator(
            SupervisorAgent supervisor,
            TripAgents agents,
            int maxSteps,
            boolean includeExecutionTrace
    ) {
        this(supervisor, agents, maxSteps, includeExecutionTrace, false, DEFAULT_WORKFLOW_TIMEOUT, DEFAULT_STEP_TIMEOUT, DEFAULT_EXECUTOR);
    }

    public DynamicTripOrchestrator(
            SupervisorAgent supervisor,
            TripAgents agents,
            int maxSteps,
            boolean includeExecutionTrace,
            boolean fastPathRouting
    ) {
        this(supervisor, agents, maxSteps, includeExecutionTrace, fastPathRouting, DEFAULT_WORKFLOW_TIMEOUT, DEFAULT_STEP_TIMEOUT, DEFAULT_EXECUTOR);
    }

    @Autowired
    public DynamicTripOrchestrator(
            SupervisorAgent supervisor,
            TripAgents agents,
            @Value("${trip.workflow.max-steps:12}") int maxSteps,
            @Value("${trip.api.include-execution-trace:true}") boolean includeExecutionTrace,
            @Value("${trip.workflow.fast-path-routing:false}") boolean fastPathRouting,
            @Value("${trip.workflow.timeout-seconds:180}") long workflowTimeoutSeconds,
            @Value("${trip.workflow.step-timeout-seconds:60}") long stepTimeoutSeconds,
            @Qualifier("tripAgentExecutor") ExecutorService executor
    ) {
        this(
                supervisor,
                agents,
                maxSteps,
                includeExecutionTrace,
                fastPathRouting,
                Duration.ofSeconds(workflowTimeoutSeconds),
                Duration.ofSeconds(stepTimeoutSeconds),
                executor
        );
    }

    public DynamicTripOrchestrator(
            SupervisorAgent supervisor,
            TripAgents agents,
            int maxSteps,
            boolean includeExecutionTrace,
            boolean fastPathRouting,
            Duration workflowTimeout,
            Duration stepTimeout,
            ExecutorService executor
    ) {
        if (maxSteps < 1) {
            throw new IllegalArgumentException(
                    "trip.workflow.max-steps must be positive."
            );
        }
        if (workflowTimeout == null || workflowTimeout.isZero() || workflowTimeout.isNegative()) {
            throw new IllegalArgumentException(
                    "trip.workflow.timeout-seconds must be positive."
            );
        }
        if (stepTimeout == null || stepTimeout.isZero() || stepTimeout.isNegative()) {
            throw new IllegalArgumentException(
                    "trip.workflow.step-timeout-seconds must be positive."
            );
        }

        this.supervisor = supervisor;
        this.agents = agents;
        this.maxSteps = maxSteps;
        this.includeExecutionTrace = includeExecutionTrace;
        this.fastPathRouting = fastPathRouting;
        this.workflowTimeoutNanos = workflowTimeout.toNanos();
        this.stepTimeoutNanos = stepTimeout.toNanos();
        this.executor = Objects.requireNonNull(executor, "executor must not be null");
    }

    public TripResponse plan(TripRequest request) {
        validateRequest(request);

        long deadlineNanos = System.nanoTime() + workflowTimeoutNanos;
        // State is local to this request.
        TripState state = TripState.start(request);
        List<WorkflowStep> history = new ArrayList<>();
        String lastActionKey = null;
        int consecutiveNoProgressRepeats = 0;

        if (log.isInfoEnabled()) {
            log.info(
                    "Workflow started: destination={}, days={}, budget={}, fastPath={}, {}",
                    TripChecks.sanitizeForLog(request.destination()),
                    request.numberOfDays(),
                    request.budget(),
                    fastPathRouting,
                    TripChecks.partySummary(request)
            );
        }

        for (int step = 1; step <= maxSteps; step++) {
            if (remainingMillis(deadlineNanos) <= 0L) {
                if (TripChecks.complete(state)) {
                    return response(
                            WorkflowStatus.COMPLETED,
                            "Estimated plan completed before timeout. "
                                    + "Prices and availability are unverified.",
                            state,
                            history
                    );
                }
                log.warn("Workflow deadline reached before step {}", step);
                return response(
                        WorkflowStatus.STEP_LIMIT_REACHED,
                        "Workflow timed out before completing an approved plan.",
                        state,
                        history
                );
            }

            List<String> itineraryIssues = TripChecks.itineraryIssues(state);
            boolean itineraryValid = itineraryIssues.isEmpty();
            boolean complete = isComplete(state, itineraryValid);
            Set<NextAction> allowed = allowedActions(state, itineraryValid, complete);

            SupervisorDecision decision = fastPathDecision(state, itineraryValid, complete);

            if (decision == null) {
                try {
                    int currentStep = step;
                    TripState currentState = state;
                    List<WorkflowStep> historySnapshot = List.copyOf(history);
                    Set<NextAction> allowedSnapshot = Set.copyOf(EnumSet.copyOf(allowed));
                    decision = callWithRetry(
                            () -> supervisor.decide(
                                    currentState,
                                    historySnapshot,
                                    allowedSnapshot,
                                    maxSteps - currentStep + 1
                            ),
                            "Supervisor step " + step,
                            deadlineNanos
                    );
                } catch (StepTimeoutException timeout) {
                    log.error("Supervisor timed out at step {}", step, timeout);
                    return response(
                            WorkflowStatus.SUPERVISOR_ERROR,
                            "The supervisor call timed out.",
                            state,
                            history
                    );
                } catch (RuntimeException exception) {
                    if (Thread.currentThread().isInterrupted() || hasInterruptedCause(exception)) {
                        throw exception;
                    }
                    log.error(
                            "Supervisor failed at step {}",
                            step,
                            exception
                    );

                    return response(
                            WorkflowStatus.SUPERVISOR_ERROR,
                            "The supervisor call or output conversion failed.",
                            state,
                            history
                    );
                }
            } else if (log.isDebugEnabled()) {
                log.debug(
                        "Fast-path step {}: action={}, reason={}",
                        step,
                        decision.action(),
                        decision.reason()
                );
            }

            if (!validDecision(decision, allowed)) {
                if (log.isWarnEnabled()) {
                    log.warn(
                            "Invalid supervisor decision at step {}: {}",
                            step,
                            TripChecks.sanitizeForLog(decision)
                    );
                }

                return response(
                        WorkflowStatus.INVALID_DECISION,
                        "The supervisor returned an invalid or unavailable action.",
                        state,
                        history
                );
            }

            String preProgressTag = progressTag(state, itineraryIssues);
            String actionKey = decision.action() + "|" + normalizeInstructions(decision.instructions());

            history.add(new WorkflowStep(
                    step,
                    decision.action(),
                    decision.reason(),
                    decision.instructions()
            ));

            if (log.isInfoEnabled()) {
                log.info(
                        "Step {}: action={}, reason={}, instructions={}",
                        step,
                        decision.action(),
                        TripChecks.sanitizeForLog(decision.reason()),
                        TripChecks.sanitizeForLog(decision.instructions())
                );
            }

            long started = System.nanoTime();
            List<String> postItineraryIssues = itineraryIssues;

            try {
                TripState currentState = state;
                String stepLabel = decision.action() + " step " + step;
                String instructions = decision.instructions();
                switch (decision.action()) {
                    case RESEARCH -> {
                        ResearchResult research = callWithRetry(
                                () -> agents.research(
                                        currentState,
                                        instructions
                                ),
                                stepLabel,
                                deadlineNanos
                        );

                        state = state.withResearch(research);
                        postItineraryIssues = TripChecks.itineraryIssues(state);

                        log.info(
                                "Research generated: accommodationOptions={}, "
                                        + "transportOptions={}, attractions={}",
                                research.accommodationOptions().size(),
                                research.transportOptions().size(),
                                research.attractions().size()
                        );
                    }

                    case BUDGET -> {
                        BudgetResult budget = callWithRetry(
                                () -> agents.budget(
                                        currentState,
                                        instructions
                                ),
                                stepLabel,
                                deadlineNanos
                        );

                        state = state.withBudget(budget);
                        postItineraryIssues = TripChecks.itineraryIssues(state);

                        log.info(
                                "Java-calculated rooms={}, vehicles={}, total={}, maximum={}, "
                                        + "withinBudget={}",
                                budget.rooms(),
                                budget.vehicles(),
                                budget.totalCost(),
                                request.budget(),
                                budget.withinBudget()
                        );
                    }

                    case ITINERARY -> {
                        state = state.withItinerary(
                                callWithRetry(
                                        () -> agents.itinerary(
                                                currentState,
                                                instructions
                                        ),
                                        stepLabel,
                                        deadlineNanos
                                )
                        );
                        postItineraryIssues = TripChecks.itineraryIssues(state);

                        if (log.isInfoEnabled()) {
                            log.info(
                                    "Itinerary validation issues: {}",
                                    TripChecks.sanitizeForLog(postItineraryIssues)
                            );
                        }
                    }

                    case REVIEW -> {
                        ReviewResult review = callWithRetry(
                                () -> agents.review(
                                        currentState,
                                        instructions
                                ),
                                stepLabel,
                                deadlineNanos
                        );

                        state = state.withReview(review);

                        if (log.isInfoEnabled()) {
                            log.info(
                                    "Review valid={}, issues={}",
                                    review.valid(),
                                    TripChecks.sanitizeForLog(review.issues())
                            );
                        }
                    }

                    case FINISH -> {
                        return response(
                                WorkflowStatus.COMPLETED,
                                "Estimated plan completed and reviewed. "
                                        + "Prices and availability are unverified.",
                                state,
                                history
                        );
                    }

                    case STOP -> {
                        return response(
                                WorkflowStatus.STOPPED,
                                TripChecks.sanitizeForLog(decision.reason()),
                                state,
                                history
                        );
                    }
                }
            } catch (StepTimeoutException timeout) {
                log.error("Action {} timed out at step {}", decision.action(), step, timeout);
                return response(
                        WorkflowStatus.AGENT_ERROR,
                        "The selected agent timed out.",
                        state,
                        history
                );
            } catch (RuntimeException exception) {
                if (Thread.currentThread().isInterrupted() || hasInterruptedCause(exception)) {
                    throw exception;
                }
                log.error(
                        "Action {} failed at step {}",
                        decision.action(),
                        step,
                        exception
                );

                return response(
                        WorkflowStatus.AGENT_ERROR,
                        "The selected agent failed or returned invalid data.",
                        state,
                        history
                );
            }

            log.info(
                    "Step {} completed in {} ms",
                    step,
                    (System.nanoTime() - started) / 1_000_000
            );

            String postProgressTag = progressTag(state, postItineraryIssues);
            if (actionKey.equals(lastActionKey) && preProgressTag.equals(postProgressTag)) {
                consecutiveNoProgressRepeats++;
                if (consecutiveNoProgressRepeats >= MAX_CONSECUTIVE_NO_PROGRESS_REPEATS) {
                    log.warn(
                            "Stopping workflow at step {} after {} repeated non-progressing {} steps",
                            step,
                            consecutiveNoProgressRepeats,
                            decision.action()
                    );
                    return response(
                            WorkflowStatus.STOPPED,
                            "Stopped after repeated non-progressing " + decision.action() + " steps.",
                            state,
                            history
                    );
                }
            } else {
                lastActionKey = actionKey;
                consecutiveNoProgressRepeats = 1;
            }
        }

        // The final permitted action may have been a successful review.
        if (TripChecks.complete(state)) {
            return response(
                    WorkflowStatus.COMPLETED,
                    "Estimated plan completed at the step limit. "
                            + "Prices and availability are unverified.",
                    state,
                    history
            );
        }

        return response(
                WorkflowStatus.STEP_LIMIT_REACHED,
                "No approved plan was completed within the step limit.",
                state,
                history
        );
    }

    /**
     * Always skips the redundant supervisor call when every check has already passed (FINISH).
     * When {@code fastPathRouting} is enabled, also bypasses supervisor LLM calls for strictly
     * deterministic initial transitions while delegating all judgment/recovery paths to the supervisor.
     */
    private SupervisorDecision fastPathDecision(
            TripState state,
            boolean itineraryValid,
            boolean complete
    ) {
        if (complete) {
            return new SupervisorDecision(
                    NextAction.FINISH,
                    "All checks passed and review approved.",
                    ""
            );
        }
        if (!fastPathRouting) {
            return null;
        }
        if (state.research() == null) {
            return new SupervisorDecision(
                    NextAction.RESEARCH,
                    "Initial research required.",
                    "Generate grounded accommodation, transport, attraction, and food estimates within the INR budget."
            );
        }
        if (state.budget() == null) {
            return new SupervisorDecision(
                    NextAction.BUDGET,
                    "Budget selection required after research.",
                    "Select accommodation, transport, and attraction IDs from current research to fit the party and budget."
            );
        }
        if (state.budget().withinBudget() && state.itinerary() == null) {
            return new SupervisorDecision(
                    NextAction.ITINERARY,
                    "Itinerary creation required after valid budget.",
                    "Build a day-by-day itinerary scheduling each selected attraction exactly once."
            );
        }
        if (itineraryValid && state.review() == null) {
            return new SupervisorDecision(
                    NextAction.REVIEW,
                    "Review required after valid itinerary.",
                    "Evaluate pacing, preferences, meal consistency, and tradeoff clarity."
            );
        }
        return null;
    }

    private Set<NextAction> allowedActions(TripState state, boolean itineraryValid, boolean complete) {
        EnumSet<NextAction> allowed = EnumSet.of(
                NextAction.RESEARCH,
                NextAction.STOP
        );

        if (state.research() != null) {
            allowed.add(NextAction.BUDGET);
        }

        if (state.budget() != null && state.budget().withinBudget()) {
            allowed.add(NextAction.ITINERARY);
        }

        if (itineraryValid) {
            allowed.add(NextAction.REVIEW);
        }

        if (complete) {
            allowed.add(NextAction.FINISH);
        }

        return allowed;
    }

    private static boolean isComplete(TripState state, boolean itineraryValid) {
        return state.research() != null
                && state.budget() != null
                && state.budget().withinBudget()
                && itineraryValid
                && state.review() != null
                && state.review().valid()
                && state.review().issues() != null
                && state.review().issues().isEmpty();
    }

    private static String progressTag(TripState state, List<String> itineraryIssues) {
        boolean hasResearch = state.research() != null;
        boolean hasBudget = state.budget() != null;
        boolean withinBudget = hasBudget && state.budget().withinBudget();
        boolean hasItinerary = state.itinerary() != null;
        boolean hasReview = state.review() != null;
        boolean reviewValid = hasReview && state.review().valid();
        int reviewIssueCount = hasReview && state.review().issues() != null ? state.review().issues().size() : -1;
        return hasResearch + ":" + hasBudget + ":" + withinBudget + ":" + hasItinerary
                + ":" + itineraryIssues.size() + ":" + hasReview + ":" + reviewValid + ":" + reviewIssueCount;
    }

    private static String normalizeInstructions(String instructions) {
        if (instructions == null || instructions.isBlank()) {
            return "";
        }
        return WHITESPACE.matcher(instructions.trim()).replaceAll(" ").toLowerCase(Locale.ROOT);
    }

    private boolean validDecision(
            SupervisorDecision decision,
            Set<NextAction> allowed
    ) {
        return decision != null
                && decision.action() != null
                && allowed.contains(decision.action())
                && decision.reason() != null
                && !decision.reason().isBlank()
                && decision.instructions() != null;
    }

    private void validateRequest(TripRequest request) {
        if (request == null
                || request.destination() == null
                || request.destination().isBlank()
                || request.destination().length() > 200
                || TripChecks.containsControlChars(request.destination())
                || request.numberOfDays() < 1
                || request.numberOfDays() > 14
                || !TripChecks.isWithinMonetaryBounds(request.budget(), false)
                || (request.preferences() != null
                && (request.preferences().length() > 4000
                || request.preferences().indexOf('\0') >= 0))) {
            throw new ResponseStatusException(
                    BAD_REQUEST,
                    "Provide a valid destination (no control characters, max 200 chars), "
                            + "1–14 days, a positive INR budget up to "
                            + TripChecks.MAX_MONETARY_AMOUNT
                            + " (max 2 decimals), and preferences of at most 4000 characters."
            );
        }

        int adults = request.effectiveAdults();
        if (adults < 1 || adults > 50) {
            throw new ResponseStatusException(
                    BAD_REQUEST,
                    "Number of adults must be between 1 and 50."
            );
        }

        List<ChildInfo> children = request.effectiveChildren();
        if (children.size() > 50) {
            throw new ResponseStatusException(
                    BAD_REQUEST,
                    "Number of children must be at most 50."
            );
        }
        for (ChildInfo child : children) {
            if (child == null || child.age() == null || child.age() < 0 || child.age() > 17) {
                throw new ResponseStatusException(
                        BAD_REQUEST,
                        "Each child must specify an age between 0 and 17."
                );
            }
        }

        if (request.requestedRooms() != null) {
            int minRooms = TripChecks.calculateMinimumRooms(request);
            if (request.requestedRooms() < minRooms || request.requestedRooms() > 50) {
                throw new ResponseStatusException(
                        BAD_REQUEST,
                        "requestedRooms must be between " + minRooms
                                + " (minimum required for this party) and 50."
                );
            }
        }
    }

    private <T> T callWithRetry(Supplier<T> call, String label, long deadlineNanos) {
        int attempt = 0;
        while (true) {
            long budgetMs = effectiveCallTimeoutMs(deadlineNanos);
            if (budgetMs <= 0L) {
                throw new StepTimeoutException(label + " exceeded workflow deadline.");
            }
            try {
                return executeWithTimeout(call, label, budgetMs);
            } catch (RuntimeException ex) {
                if (Thread.currentThread().isInterrupted() || hasInterruptedCause(ex)) {
                    throw ex;
                }
                if (ex instanceof StepTimeoutException || isNonRetryableClientError(ex)) {
                    throw ex;
                }
                boolean rateLimited = isRateLimitException(ex);
                boolean transientFailure = !rateLimited && isTransientNetworkOrServerException(ex);
                boolean badJson = !rateLimited && !transientFailure && isJsonParseException(ex);
                int maxRetriesForError = (rateLimited || transientFailure)
                        ? MAX_TRANSIENT_RETRIES
                        : (badJson ? 1 : 0);
                if (attempt >= maxRetriesForError) {
                    throw ex;
                }
                attempt++;
                long waitMs = computeBackoffMs(ex, rateLimited, transientFailure, attempt);
                long remainingMs = remainingMillis(deadlineNanos);
                if (waitMs >= remainingMs) {
                    log.warn(
                            "{} failed ({}); skipping retry because backoff {} ms exceeds remaining deadline {} ms",
                            label,
                            failureKind(rateLimited, transientFailure),
                            waitMs,
                            remainingMs
                    );
                    throw ex;
                }
                log.warn(
                        "{} failed ({}); retrying attempt {}/{} in {} ms",
                        label,
                        failureKind(rateLimited, transientFailure),
                        attempt,
                        maxRetriesForError,
                        waitMs
                );
                sleepQuietly(waitMs);
            }
        }
    }

    private <T> T executeWithTimeout(Supplier<T> call, String label, long timeoutMs) {
        Map<String, String> mdcContext = MDC.getCopyOfContextMap();
        Future<T> future = executor.submit(() -> {
            if (mdcContext != null) {
                MDC.setContextMap(mdcContext);
            }
            try {
                return call.get();
            } finally {
                MDC.clear();
            }
        });
        try {
            return future.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException timeout) {
            future.cancel(true);
            throw new StepTimeoutException(label + " timed out after " + timeoutMs + " ms.", timeout);
        } catch (InterruptedException interrupted) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while executing " + label + ".", interrupted);
        } catch (ExecutionException ex) {
            Throwable cause = ex.getCause();
            if (cause instanceof RuntimeException runtime) {
                throw runtime;
            }
            if (cause instanceof Error error) {
                throw error;
            }
            if (cause instanceof InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted while executing " + label + ".", interrupted);
            }
            throw new IllegalStateException(label + " failed.", cause);
        }
    }

    private long effectiveCallTimeoutMs(long deadlineNanos) {
        long remainingMs = remainingMillis(deadlineNanos);
        long stepMs = TimeUnit.NANOSECONDS.toMillis(stepTimeoutNanos);
        return Math.min(remainingMs, stepMs);
    }

    private static long remainingMillis(long deadlineNanos) {
        return TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime());
    }

    private long computeBackoffMs(Throwable ex, boolean rateLimited, boolean transientFailure, int attempt) {
        if (rateLimited) {
            long parsed = parseRateLimitWaitMs(ex, attempt);
            long jitter = ThreadLocalRandom.current().nextLong(0L, 100L);
            return Math.min(MAX_RATE_LIMIT_WAIT_MS, parsed + jitter);
        }
        if (transientFailure) {
            long exp = TRANSIENT_BASE_BACKOFF_MS * (1L << Math.min(attempt - 1, 5));
            long jitter = ThreadLocalRandom.current().nextLong(0L, TRANSIENT_JITTER_MS);
            return Math.min(MAX_RATE_LIMIT_WAIT_MS, exp + jitter);
        }
        return JSON_RETRY_BASE_MS + ThreadLocalRandom.current().nextLong(0L, 100L);
    }

    private static String failureKind(boolean rateLimited, boolean transientFailure) {
        if (rateLimited) {
            return "rate limit";
        }
        if (transientFailure) {
            return "transient server/network error";
        }
        return "malformed JSON";
    }

    private boolean isNonRetryableClientError(Throwable ex) {
        if (ex instanceof IllegalArgumentException
                || ex instanceof NullPointerException
                || ex instanceof ResponseStatusException) {
            return true;
        }
        for (Throwable current = ex; current != null; current = current.getCause()) {
            String msg = current.getMessage();
            if (msg != null) {
                String lower = msg.toLowerCase(Locale.ROOT);
                if (lower.contains("no credits remaining")
                        || lower.contains("insufficient_quota")
                        || lower.contains("billing_not_active")
                        || lower.contains("quota exceeded")
                        || HTTP_4XX_NON_RETRYABLE.matcher(msg).find()) {
                    return true;
                }
            }
        }
        return false;
    }

    private boolean isRateLimitException(Throwable ex) {
        for (Throwable current = ex; current != null; current = current.getCause()) {
            String name = current.getClass().getSimpleName();
            String msg = current.getMessage();
            if ("RateLimitException".equals(name)
                    || (msg != null && (HTTP_429_STATUS.matcher(msg).find()
                    || msg.toLowerCase(Locale.ROOT).contains("rate limit reached")))) {
                return true;
            }
        }
        return false;
    }

    private boolean isTransientNetworkOrServerException(Throwable ex) {
        for (Throwable current = ex; current != null; current = current.getCause()) {
            if (current instanceof SocketTimeoutException
                    || current instanceof ConnectException
                    || current instanceof TimeoutException) {
                return true;
            }
            String name = current.getClass().getSimpleName();
            if ("InternalServerException".equals(name)
                    || "ServiceUnavailableException".equals(name)
                    || "ResourceAccessException".equals(name)) {
                return true;
            }
            String msg = current.getMessage();
            if (msg != null && HTTP_5XX_STATUS.matcher(msg).find()) {
                return true;
            }
        }
        return false;
    }

    private boolean isJsonParseException(Throwable ex) {
        for (Throwable current = ex; current != null; current = current.getCause()) {
            String name = current.getClass().getName();
            if (name.contains("StreamReadException")
                    || name.contains("JsonParseException")
                    || name.contains("MismatchedInputException")) {
                return true;
            }
        }
        return false;
    }

    private long parseRateLimitWaitMs(Throwable ex, int attempt) {
        for (Throwable current = ex; current != null; current = current.getCause()) {
            String message = current.getMessage();
            if (message == null) {
                continue;
            }
            Matcher msMatcher = RETRY_AFTER_MS.matcher(message);
            if (msMatcher.find()) {
                long parsed = (long) Math.ceil(Double.parseDouble(msMatcher.group(1))) + 100L;
                return Math.clamp(parsed, 100L, MAX_RATE_LIMIT_WAIT_MS);
            }
            Matcher minSecMatcher = RETRY_AFTER_MIN_SEC.matcher(message);
            if (minSecMatcher.find()) {
                double minutes = Double.parseDouble(minSecMatcher.group(1));
                double seconds = minSecMatcher.group(2) == null ? 0.0 : Double.parseDouble(minSecMatcher.group(2));
                long parsed = (long) Math.ceil((minutes * 60.0 + seconds) * 1000.0) + 100L;
                return Math.clamp(parsed, 100L, MAX_RATE_LIMIT_WAIT_MS);
            }
            Matcher secMatcher = RETRY_AFTER_SECONDS.matcher(message);
            if (secMatcher.find()) {
                long parsed = (long) Math.ceil(Double.parseDouble(secMatcher.group(1)) * 1000.0) + 100L;
                return Math.clamp(parsed, 100L, MAX_RATE_LIMIT_WAIT_MS);
            }
        }
        return Math.min(MAX_RATE_LIMIT_WAIT_MS, DEFAULT_RATE_LIMIT_WAIT_MS * (1L << Math.min(attempt - 1, 3)));
    }

    private static boolean hasInterruptedCause(Throwable ex) {
        for (Throwable current = ex; current != null; current = current.getCause()) {
            if (current instanceof InterruptedException) {
                return true;
            }
        }
        return false;
    }

    private void sleepQuietly(long waitMs) {
        try {
            Thread.sleep(waitMs);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while waiting to retry LLM call.", interrupted);
        }
    }

    private TripResponse response(
            WorkflowStatus status,
            String message,
            TripState state,
            List<WorkflowStep> history
    ) {
        log.info("Workflow ended: status={}", status);

        return new TripResponse(
                status,
                message,
                state,
                includeExecutionTrace ? List.copyOf(history) : List.of()
        );
    }

    private static final class StepTimeoutException extends RuntimeException {
        StepTimeoutException(String message) {
            super(message);
        }

        StepTimeoutException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}