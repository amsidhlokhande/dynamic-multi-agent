package com.amsidh.mvc.service;

import com.amsidh.mvc.dto.*;
import com.amsidh.mvc.util.TripChecks;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.springframework.http.HttpStatus.BAD_REQUEST;

@Service
public class DynamicTripOrchestrator {

    private static final Logger log =
            LoggerFactory.getLogger(DynamicTripOrchestrator.class);
    private static final int MAX_TRANSIENT_RETRIES = 2;
    private static final long DEFAULT_RATE_LIMIT_WAIT_MS = 3_000L;
    private static final long MAX_RATE_LIMIT_WAIT_MS = 20_000L;
    private static final Pattern RETRY_AFTER_MIN_SEC =
            Pattern.compile("try again in\\s+(\\d+)m(?:\\s*(\\d+(?:\\.\\d+)?)s)?", Pattern.CASE_INSENSITIVE);
    private static final Pattern RETRY_AFTER_SECONDS =
            Pattern.compile("try again in\\s+(\\d+(?:\\.\\d+)?)s", Pattern.CASE_INSENSITIVE);
    private static final Pattern RETRY_AFTER_MS =
            Pattern.compile("try again in\\s+(\\d+(?:\\.\\d+)?)ms", Pattern.CASE_INSENSITIVE);
    private static final Pattern HTTP_429_STATUS =
            Pattern.compile("(?:^|\\bHTTP\\s*)429\\s*:", Pattern.CASE_INSENSITIVE);

    private final SupervisorAgent supervisor;
    private final TripAgents agents;
    private final int maxSteps;
    private final boolean includeExecutionTrace;

    public DynamicTripOrchestrator(
            SupervisorAgent supervisor,
            TripAgents agents,
            int maxSteps
    ) {
        this(supervisor, agents, maxSteps, true);
    }

    @Autowired
    public DynamicTripOrchestrator(
            SupervisorAgent supervisor,
            TripAgents agents,
            @Value("${trip.workflow.max-steps:12}") int maxSteps,
            @Value("${trip.api.include-execution-trace:true}") boolean includeExecutionTrace
    ) {
        if (maxSteps < 1) {
            throw new IllegalArgumentException(
                    "trip.workflow.max-steps must be positive."
            );
        }

        this.supervisor = supervisor;
        this.agents = agents;
        this.maxSteps = maxSteps;
        this.includeExecutionTrace = includeExecutionTrace;
    }

    public TripResponse plan(TripRequest request) {
        validateRequest(request);

        // State is local to this request.
        TripState state = TripState.start(request);
        List<WorkflowStep> history = new ArrayList<>();

        log.info(
                "Workflow started: destination={}, days={}, budget={}, {}",
                TripChecks.sanitizeForLog(request.destination()),
                request.numberOfDays(),
                request.budget(),
                TripChecks.partySummary(request)
        );

        for (int step = 1; step <= maxSteps; step++) {
            Set<NextAction> allowed = allowedActions(state);

            SupervisorDecision decision;

            try {
                int currentStep = step;
                TripState currentState = state;
                List<WorkflowStep> historySnapshot = List.copyOf(history);
                Set<NextAction> allowedSnapshot = Set.copyOf(allowed);
                decision = callWithRetry(
                        () -> supervisor.decide(
                                currentState,
                                historySnapshot,
                                allowedSnapshot,
                                maxSteps - currentStep + 1
                        ),
                        "Supervisor step " + step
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

            if (!validDecision(decision, allowed)) {
                log.warn(
                        "Invalid supervisor decision at step {}: {}",
                        step,
                        TripChecks.sanitizeForLog(decision)
                );

                return response(
                        WorkflowStatus.INVALID_DECISION,
                        "The supervisor returned an invalid or unavailable action.",
                        state,
                        history
                );
            }

            history.add(new WorkflowStep(
                    step,
                    decision.action(),
                    decision.reason(),
                    decision.instructions()
            ));

            log.info(
                    "Step {}: action={}, reason={}, instructions={}",
                    step,
                    decision.action(),
                    TripChecks.sanitizeForLog(decision.reason()),
                    TripChecks.sanitizeForLog(decision.instructions())
            );

            long started = System.nanoTime();

            try {
                TripState currentState = state;
                String stepLabel = decision.action() + " step " + step;
                switch (decision.action()) {
                    case RESEARCH -> {
                        ResearchResult research = callWithRetry(
                                () -> agents.research(
                                        currentState,
                                        decision.instructions()
                                ),
                                stepLabel
                        );

                        state = state.withResearch(research);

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
                                        decision.instructions()
                                ),
                                stepLabel
                        );

                        state = state.withBudget(budget);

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
                                                decision.instructions()
                                        ),
                                        stepLabel
                                )
                        );

                        log.info(
                                "Itinerary validation issues: {}",
                                TripChecks.sanitizeForLog(TripChecks.itineraryIssues(state))
                        );
                    }

                    case REVIEW -> {
                        ReviewResult review = callWithRetry(
                                () -> agents.review(
                                        currentState,
                                        decision.instructions()
                                ),
                                stepLabel
                        );

                        state = state.withReview(review);

                        log.info(
                                "Review valid={}, issues={}",
                                review.valid(),
                                TripChecks.sanitizeForLog(review.issues())
                        );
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

    private Set<NextAction> allowedActions(TripState state) {
        EnumSet<NextAction> allowed = EnumSet.of(
                NextAction.RESEARCH,
                NextAction.STOP
        );

        if (state.research() != null) {
            allowed.add(NextAction.BUDGET);
        }

        if (state.budget() != null
                && state.budget().withinBudget()) {
            allowed.add(NextAction.ITINERARY);
        }

        if (TripChecks.itineraryIssues(state).isEmpty()) {
            allowed.add(NextAction.REVIEW);
        }

        if (TripChecks.complete(state)) {
            allowed.add(NextAction.FINISH);
        }

        return allowed;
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

    private <T> T callWithRetry(Supplier<T> call, String label) {
        int attempt = 0;
        while (true) {
            try {
                return call.get();
            } catch (RuntimeException ex) {
                boolean rateLimited = isRateLimitException(ex);
                boolean badJson = isJsonParseException(ex);
                int maxRetriesForError = rateLimited ? MAX_TRANSIENT_RETRIES : (badJson ? 1 : 0);
                if (attempt >= maxRetriesForError) {
                    throw ex;
                }
                attempt++;
                long waitMs = rateLimited ? parseRateLimitWaitMs(ex) : 250L;
                log.warn(
                        "{} failed ({}); retrying attempt {}/{} in {} ms",
                        label,
                        rateLimited ? "rate limit" : "malformed JSON",
                        attempt,
                        maxRetriesForError,
                        waitMs
                );
                sleepQuietly(waitMs);
            }
        }
    }

    private boolean isRateLimitException(Throwable ex) {
        // First pass: never retry hard billing/quota exhaustion anywhere in the cause chain.
        for (Throwable current = ex; current != null; current = current.getCause()) {
            String msg = current.getMessage();
            if (msg != null) {
                String lower = msg.toLowerCase(java.util.Locale.ROOT);
                if (lower.contains("no credits remaining")
                        || lower.contains("insufficient_quota")
                        || lower.contains("billing_not_active")
                        || lower.contains("quota exceeded")) {
                    return false;
                }
            }
        }
        for (Throwable current = ex; current != null; current = current.getCause()) {
            String name = current.getClass().getSimpleName();
            String msg = current.getMessage();
            if ("RateLimitException".equals(name)
                    || (msg != null && (HTTP_429_STATUS.matcher(msg).find()
                    || msg.toLowerCase(java.util.Locale.ROOT).contains("rate limit reached")))) {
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

    private long parseRateLimitWaitMs(Throwable ex) {
        for (Throwable current = ex; current != null; current = current.getCause()) {
            String message = current.getMessage();
            if (message == null) {
                continue;
            }
            Matcher minSecMatcher = RETRY_AFTER_MIN_SEC.matcher(message);
            if (minSecMatcher.find()) {
                double minutes = Double.parseDouble(minSecMatcher.group(1));
                double seconds = minSecMatcher.group(2) == null ? 0.0 : Double.parseDouble(minSecMatcher.group(2));
                long parsed = (long) Math.ceil((minutes * 60.0 + seconds) * 1000.0) + 500L;
                return Math.clamp(parsed, 500L, MAX_RATE_LIMIT_WAIT_MS);
            }
            Matcher msMatcher = RETRY_AFTER_MS.matcher(message);
            if (msMatcher.find()) {
                long parsed = (long) Math.ceil(Double.parseDouble(msMatcher.group(1))) + 500L;
                return Math.clamp(parsed, 500L, MAX_RATE_LIMIT_WAIT_MS);
            }
            Matcher secMatcher = RETRY_AFTER_SECONDS.matcher(message);
            if (secMatcher.find()) {
                long parsed = (long) Math.ceil(Double.parseDouble(secMatcher.group(1)) * 1000.0) + 500L;
                return Math.clamp(parsed, 500L, MAX_RATE_LIMIT_WAIT_MS);
            }
        }
        return DEFAULT_RATE_LIMIT_WAIT_MS;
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
}