package com.amsidh.mvc.service;

import com.amsidh.mvc.dto.*;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.Executors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class DynamicTripOrchestratorTest {

    private static final TripRequest VALID_REQUEST = new TripRequest(
            "Jaipur",
            2,
            new BigDecimal("10000"),
            "Heritage",
            2,
            List.of(new ChildInfo(3, false)),
            null
    );

    private static ResearchResult research() {
        return new ResearchResult(
                List.of(new AccommodationOption("A1", "Hotel", new BigDecimal("2500"))),
                List.of(new TransportOption("T1", "Cab", new BigDecimal("1000"), 4)),
                List.of(new AttractionOption("AT1", "Amber Fort", "North", new BigDecimal("500"), new BigDecimal("250"))),
                new BigDecimal("600"),
                new BigDecimal("350"),
                List.of("Unverified INR estimates.")
        );
    }

    private static BudgetResult budgetWithin() {
        return new BudgetResult(
                new BudgetProposal("A1", "T1", List.of("AT1"), "Fits"),
                1,
                1,
                new BigDecimal("2500"),
                new BigDecimal("2000"),
                new BigDecimal("2400"),
                new BigDecimal("1000"),
                new BigDecimal("7900"),
                true
        );
    }

    private static ItineraryResult itinerary() {
        return new ItineraryResult(
                List.of(
                        new DayPlan(1, List.of("AT1"), "Fort", "Lunch", "Rest"),
                        new DayPlan(2, List.of(), "Walk", "Lunch", "Depart")
                ),
                "2-day schedule"
        );
    }

    @Test
    void constructor_rejectsNonPositiveMaxSteps() {
        assertThatThrownBy(() -> new DynamicTripOrchestrator(mock(SupervisorAgent.class), mock(TripAgents.class), 0))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("positive");
    }

    @Test
    void plan_rejectsInvalidRequestsWithoutCallingAgents() {
        SupervisorAgent supervisor = mock(SupervisorAgent.class);
        TripAgents agents = mock(TripAgents.class);
        DynamicTripOrchestrator orchestrator = new DynamicTripOrchestrator(supervisor, agents, 12);

        List<TripRequest> invalid = List.of(
                new TripRequest("   ", 2, new BigDecimal("5000"), "", 1, null, null),
                new TripRequest("Jaipur", 0, new BigDecimal("5000"), "", 1, null, null),
                new TripRequest("Jaipur", 15, new BigDecimal("5000"), "", 1, null, null),
                new TripRequest("Jaipur", 2, BigDecimal.ZERO, "", 1, null, null),
                new TripRequest("Jaipur", 2, new BigDecimal("-100"), "", 1, null, null),
                new TripRequest("Jaipur", 2, new BigDecimal("5000"), "x".repeat(4001), 1, null, null),
                new TripRequest("Jaipur", 2, new BigDecimal("5000"), "", 0, null, null),
                new TripRequest("Jaipur", 2, new BigDecimal("5000"), "", 2, List.of(new ChildInfo(-1, false)), null),
                new TripRequest("Jaipur", 2, new BigDecimal("5000"), "", 2, List.of(new ChildInfo(18, false)), null),
                new TripRequest("Jaipur", 2, new BigDecimal("5000"), "", 2, List.of(new ChildInfo(null, false)), null),
                // 2 adults + 1 child age 7 requires min 2 rooms; requestedRooms=1 must fail
                new TripRequest("Jaipur", 2, new BigDecimal("5000"), "", 2, List.of(new ChildInfo(7, false)), 1),
                // Security: control chars in destination, null byte in prefs, excessive/high-scale budgets
                new TripRequest("Goa\r\nINFO fake log", 2, new BigDecimal("5000"), "", 1, null, null),
                new TripRequest("Goa", 2, new BigDecimal("5000"), "veg\0food", 1, null, null),
                new TripRequest("Goa", 2, new BigDecimal("1E+99999"), "", 1, null, null),
                new TripRequest("Goa", 2, new BigDecimal("100000001"), "", 1, null, null),
                new TripRequest("Goa", 2, new BigDecimal("5000.123"), "", 1, null, null)
        );

        for (TripRequest req : invalid) {
            assertThatThrownBy(() -> orchestrator.plan(req))
                    .isInstanceOf(ResponseStatusException.class)
                    .extracting(ex -> ((ResponseStatusException) ex).getStatusCode())
                    .isEqualTo(HttpStatus.BAD_REQUEST);
        }

        verifyNoInteractions(supervisor, agents);
    }

    @Test
    void plan_completesHappyPathWithReviewRevisionLoop() {
        SupervisorAgent supervisor = mock(SupervisorAgent.class);
        TripAgents agents = mock(TripAgents.class);
        DynamicTripOrchestrator orchestrator = new DynamicTripOrchestrator(supervisor, agents, 12);

        when(supervisor.decide(any(), anyList(), anySet(), anyInt())).thenReturn(
                new SupervisorDecision(NextAction.RESEARCH, "Need research", "Find options"),
                new SupervisorDecision(NextAction.BUDGET, "Need budget", "Pick options"),
                new SupervisorDecision(NextAction.ITINERARY, "Need schedule", "Plan days"),
                new SupervisorDecision(NextAction.REVIEW, "Review draft", "Check quality"),
                new SupervisorDecision(NextAction.ITINERARY, "Revise schedule", "Fix meal wording"),
                new SupervisorDecision(NextAction.REVIEW, "Re-review", "Verify fix"),
                new SupervisorDecision(NextAction.FINISH, "Complete", "Return plan")
        );
        when(agents.research(any(), anyString())).thenReturn(research());
        when(agents.budget(any(), anyString())).thenReturn(budgetWithin());
        when(agents.itinerary(any(), anyString())).thenReturn(itinerary());
        when(agents.review(any(), anyString())).thenReturn(
                new ReviewResult(false, List.of("Meal contradiction"), List.of("Fix wording"), "Needs revision"),
                new ReviewResult(true, List.of(), List.of(), "Approved")
        );

        TripResponse response = orchestrator.plan(VALID_REQUEST);

        assertThat(response.status()).isEqualTo(WorkflowStatus.COMPLETED);
        assertThat(response.executionTrace()).hasSize(7);
        assertThat(response.state().review().valid()).isTrue();
    }

    @Test
    void plan_returnsStoppedWithSupervisorReason() {
        SupervisorAgent supervisor = mock(SupervisorAgent.class);
        TripAgents agents = mock(TripAgents.class);
        DynamicTripOrchestrator orchestrator = new DynamicTripOrchestrator(supervisor, agents, 12);

        when(supervisor.decide(any(), anyList(), anySet(), anyInt()))
                .thenReturn(new SupervisorDecision(NextAction.STOP, "Budget infeasible", ""));

        TripResponse response = orchestrator.plan(VALID_REQUEST);

        assertThat(response.status()).isEqualTo(WorkflowStatus.STOPPED);
        assertThat(response.message()).isEqualTo("Budget infeasible");
        assertThat(response.executionTrace()).hasSize(1);
    }

    @Test
    void plan_handlesInvalidDecisionAndErrorsWithoutLeakingExceptions() {
        SupervisorAgent supervisor = mock(SupervisorAgent.class);
        TripAgents agents = mock(TripAgents.class);
        DynamicTripOrchestrator orchestrator = new DynamicTripOrchestrator(supervisor, agents, 12);

        when(supervisor.decide(any(), anyList(), anySet(), anyInt()))
                .thenReturn(new SupervisorDecision(NextAction.FINISH, "Too early", ""));
        TripResponse invalid = orchestrator.plan(VALID_REQUEST);
        assertThat(invalid.status()).isEqualTo(WorkflowStatus.INVALID_DECISION);
        assertThat(invalid.executionTrace()).isEmpty();

        when(supervisor.decide(any(), anyList(), anySet(), anyInt()))
                .thenThrow(new RuntimeException("boom"));
        TripResponse supErr = orchestrator.plan(VALID_REQUEST);
        assertThat(supErr.status()).isEqualTo(WorkflowStatus.SUPERVISOR_ERROR);
        assertThat(supErr.executionTrace()).isEmpty();

        doReturn(new SupervisorDecision(NextAction.RESEARCH, "Go", "Research"))
                .when(supervisor).decide(any(), anyList(), anySet(), anyInt());
        when(agents.research(any(), anyString())).thenThrow(new IllegalStateException("timeout"));
        TripResponse agentErr = orchestrator.plan(VALID_REQUEST);
        assertThat(agentErr.status()).isEqualTo(WorkflowStatus.AGENT_ERROR);
        assertThat(agentErr.executionTrace()).hasSize(1);
    }

    @Test
    void plan_completesWhenFinalAllowedStepPassesReview() {
        SupervisorAgent supervisor = mock(SupervisorAgent.class);
        TripAgents agents = mock(TripAgents.class);
        DynamicTripOrchestrator orchestrator = new DynamicTripOrchestrator(supervisor, agents, 4);

        when(supervisor.decide(any(), anyList(), anySet(), anyInt())).thenReturn(
                new SupervisorDecision(NextAction.RESEARCH, "Step 1", ""),
                new SupervisorDecision(NextAction.BUDGET, "Step 2", ""),
                new SupervisorDecision(NextAction.ITINERARY, "Step 3", ""),
                new SupervisorDecision(NextAction.REVIEW, "Step 4", "")
        );
        when(agents.research(any(), anyString())).thenReturn(research());
        when(agents.budget(any(), anyString())).thenReturn(budgetWithin());
        when(agents.itinerary(any(), anyString())).thenReturn(itinerary());
        when(agents.review(any(), anyString()))
                .thenReturn(new ReviewResult(true, List.of(), List.of(), "Approved"));

        TripResponse response = orchestrator.plan(VALID_REQUEST);

        assertThat(response.status()).isEqualTo(WorkflowStatus.COMPLETED);
        assertThat(response.message()).contains("step limit");
        assertThat(response.executionTrace()).hasSize(4);
    }

    @Test
    void plan_returnsStepLimitReachedWhenIncomplete() {
        SupervisorAgent supervisor = mock(SupervisorAgent.class);
        TripAgents agents = mock(TripAgents.class);
        DynamicTripOrchestrator orchestrator = new DynamicTripOrchestrator(supervisor, agents, 2);

        when(supervisor.decide(any(), anyList(), anySet(), anyInt())).thenReturn(
                new SupervisorDecision(NextAction.RESEARCH, "Try 1", ""),
                new SupervisorDecision(NextAction.RESEARCH, "Try 2", "")
        );
        when(agents.research(any(), anyString())).thenReturn(research());

        TripResponse response = orchestrator.plan(VALID_REQUEST);

        assertThat(response.status()).isEqualTo(WorkflowStatus.STEP_LIMIT_REACHED);
        assertThat(response.executionTrace()).hasSize(2);
    }

    @Test
    void plan_retriesTransientRateLimitAndRecovers() {
        SupervisorAgent supervisor = mock(SupervisorAgent.class);
        TripAgents agents = mock(TripAgents.class);
        DynamicTripOrchestrator orchestrator = new DynamicTripOrchestrator(supervisor, agents, 12);

        when(supervisor.decide(any(), anyList(), anySet(), anyInt()))
                .thenThrow(new RuntimeException("429: Rate limit reached. Please try again in 1ms."))
                .thenReturn(new SupervisorDecision(NextAction.STOP, "Recovered", ""));

        long started = System.nanoTime();
        TripResponse response = orchestrator.plan(VALID_REQUEST);
        long elapsedMs = Duration.ofNanos(System.nanoTime() - started).toMillis();

        assertThat(response.status()).isEqualTo(WorkflowStatus.STOPPED);
        assertThat(response.message()).isEqualTo("Recovered");
        // Ensures "1ms" is not misparsed as "1m" (which previously slept 20s).
        assertThat(elapsedMs).isLessThan(2_000L);
    }

    @Test
    void plan_doesNotRetryHardNoCreditsError() {
        SupervisorAgent supervisor = mock(SupervisorAgent.class);
        TripAgents agents = mock(TripAgents.class);
        DynamicTripOrchestrator orchestrator = new DynamicTripOrchestrator(supervisor, agents, 12);

        when(supervisor.decide(any(), anyList(), anySet(), anyInt()))
                .thenThrow(new RuntimeException("429: You have no credits remaining."));

        TripResponse response = orchestrator.plan(VALID_REQUEST);

        assertThat(response.status()).isEqualTo(WorkflowStatus.SUPERVISOR_ERROR);
        assertThat(response.executionTrace()).isEmpty();
        verify(supervisor, times(1)).decide(any(), anyList(), anySet(), anyInt());
    }

    @Test
    void plan_doesNotRetryUnrelatedErrorContaining429Digits() {
        SupervisorAgent supervisor = mock(SupervisorAgent.class);
        TripAgents agents = mock(TripAgents.class);
        DynamicTripOrchestrator orchestrator = new DynamicTripOrchestrator(supervisor, agents, 12);

        when(supervisor.decide(any(), anyList(), anySet(), anyInt()))
                .thenThrow(new IllegalArgumentException("Unknown attraction ID: AT429"));

        TripResponse response = orchestrator.plan(VALID_REQUEST);

        assertThat(response.status()).isEqualTo(WorkflowStatus.SUPERVISOR_ERROR);
        verify(supervisor, times(1)).decide(any(), anyList(), anySet(), anyInt());
    }

    @Test
    void plan_doesNotRetryCaseInsensitiveBillingErrors() {
        SupervisorAgent supervisor = mock(SupervisorAgent.class);
        TripAgents agents = mock(TripAgents.class);
        DynamicTripOrchestrator orchestrator = new DynamicTripOrchestrator(supervisor, agents, 12);

        when(supervisor.decide(any(), anyList(), anySet(), anyInt()))
                .thenThrow(new RuntimeException("Wrapper", new RuntimeException("429: Quota Exceeded for org")));

        TripResponse response = orchestrator.plan(VALID_REQUEST);

        assertThat(response.status()).isEqualTo(WorkflowStatus.SUPERVISOR_ERROR);
        verify(supervisor, times(1)).decide(any(), anyList(), anySet(), anyInt());
    }

    @Test
    void plan_retriesRateLimitInCauseChainAndRecovers() {
        SupervisorAgent supervisor = mock(SupervisorAgent.class);
        TripAgents agents = mock(TripAgents.class);
        DynamicTripOrchestrator orchestrator = new DynamicTripOrchestrator(supervisor, agents, 12);

        when(supervisor.decide(any(), anyList(), anySet(), anyInt()))
                .thenThrow(new RuntimeException("Wrapped", new RuntimeException("429: Rate limit reached. Please try again in 1ms.")))
                .thenReturn(new SupervisorDecision(NextAction.STOP, "Recovered from cause", ""));

        TripResponse response = orchestrator.plan(VALID_REQUEST);

        assertThat(response.status()).isEqualTo(WorkflowStatus.STOPPED);
        assertThat(response.message()).isEqualTo("Recovered from cause");
        verify(supervisor, times(2)).decide(any(), anyList(), anySet(), anyInt());
    }

    @Test
    void plan_propagatesInterruptedExceptionInsteadOfReturning200() {
        SupervisorAgent supervisor = mock(SupervisorAgent.class);
        TripAgents agents = mock(TripAgents.class);
        DynamicTripOrchestrator orchestrator = new DynamicTripOrchestrator(supervisor, agents, 12);

        when(supervisor.decide(any(), anyList(), anySet(), anyInt()))
                .thenThrow(new IllegalStateException("Interrupted", new InterruptedException("shutdown")));

        assertThatThrownBy(() -> orchestrator.plan(VALID_REQUEST))
                .isInstanceOf(IllegalStateException.class)
                .hasCauseInstanceOf(InterruptedException.class);
    }

    @Test
    void plan_redactsExecutionTraceWhenDisabledAndSanitizesStopReason() {
        SupervisorAgent supervisor = mock(SupervisorAgent.class);
        TripAgents agents = mock(TripAgents.class);
        DynamicTripOrchestrator orchestrator = new DynamicTripOrchestrator(supervisor, agents, 12, false);

        when(supervisor.decide(any(), anyList(), anySet(), anyInt()))
                .thenReturn(new SupervisorDecision(NextAction.STOP, "Total > budget\r\n\u001B[31mstop", "internal rule"));

        TripResponse response = orchestrator.plan(VALID_REQUEST);

        assertThat(response.status()).isEqualTo(WorkflowStatus.STOPPED);
        assertThat(response.executionTrace()).isEmpty();
        assertThat(response.message())
                .contains("Total > budget")
                .doesNotContain("&gt;")
                .doesNotContain("\r")
                .doesNotContain("\n")
                .doesNotContain("\u001B");
    }

    @Test
    void plan_propagatesDeeplyNestedInterruptedExceptionFromAgent() {
        SupervisorAgent supervisor = mock(SupervisorAgent.class);
        TripAgents agents = mock(TripAgents.class);
        DynamicTripOrchestrator orchestrator = new DynamicTripOrchestrator(supervisor, agents, 12);

        when(supervisor.decide(any(), anyList(), anySet(), anyInt()))
                .thenReturn(new SupervisorDecision(NextAction.RESEARCH, "Need options", "Find options"));
        when(agents.research(any(), anyString()))
                .thenThrow(new RuntimeException("outer", new IllegalStateException("mid", new InterruptedException("shutdown"))));

        assertThatThrownBy(() -> orchestrator.plan(VALID_REQUEST))
                .isInstanceOf(RuntimeException.class)
                .hasRootCauseInstanceOf(InterruptedException.class);
    }

    @Test
    void plan_autoFinishesWithoutCallingSupervisorOnceReviewPasses() {
        SupervisorAgent supervisor = mock(SupervisorAgent.class);
        TripAgents agents = mock(TripAgents.class);
        DynamicTripOrchestrator orchestrator = new DynamicTripOrchestrator(supervisor, agents, 12);

        when(supervisor.decide(any(), anyList(), anySet(), anyInt())).thenReturn(
                new SupervisorDecision(NextAction.RESEARCH, "Step 1", ""),
                new SupervisorDecision(NextAction.BUDGET, "Step 2", ""),
                new SupervisorDecision(NextAction.ITINERARY, "Step 3", ""),
                new SupervisorDecision(NextAction.REVIEW, "Step 4", "")
        );
        when(agents.research(any(), anyString())).thenReturn(research());
        when(agents.budget(any(), anyString())).thenReturn(budgetWithin());
        when(agents.itinerary(any(), anyString())).thenReturn(itinerary());
        when(agents.review(any(), anyString())).thenReturn(new ReviewResult(true, List.of(), List.of(), "Approved"));

        TripResponse response = orchestrator.plan(VALID_REQUEST);

        assertThat(response.status()).isEqualTo(WorkflowStatus.COMPLETED);
        assertThat(response.executionTrace()).hasSize(5);
        assertThat(response.executionTrace().getLast().action()).isEqualTo(NextAction.FINISH);
        verify(supervisor, times(4)).decide(any(), anyList(), anySet(), anyInt());
    }

    @Test
    void plan_fastPathRoutingSkipsAllSupervisorCallsOnHappyPath() {
        SupervisorAgent supervisor = mock(SupervisorAgent.class);
        TripAgents agents = mock(TripAgents.class);
        DynamicTripOrchestrator orchestrator = new DynamicTripOrchestrator(supervisor, agents, 12, true, true);

        when(agents.research(any(), anyString())).thenReturn(research());
        when(agents.budget(any(), anyString())).thenReturn(budgetWithin());
        when(agents.itinerary(any(), anyString())).thenReturn(itinerary());
        when(agents.review(any(), anyString())).thenReturn(new ReviewResult(true, List.of(), List.of(), "Approved"));

        TripResponse response = orchestrator.plan(VALID_REQUEST);

        assertThat(response.status()).isEqualTo(WorkflowStatus.COMPLETED);
        assertThat(response.executionTrace()).hasSize(5);
        verifyNoInteractions(supervisor);
        verify(agents, times(1)).research(any(), anyString());
        verify(agents, times(1)).budget(any(), anyString());
        verify(agents, times(1)).itinerary(any(), anyString());
        verify(agents, times(1)).review(any(), anyString());
    }

    @Test
    void plan_fastPathRoutingFallsBackToSupervisorOnRejectedReview() {
        SupervisorAgent supervisor = mock(SupervisorAgent.class);
        TripAgents agents = mock(TripAgents.class);
        DynamicTripOrchestrator orchestrator = new DynamicTripOrchestrator(supervisor, agents, 12, true, true);

        when(agents.research(any(), anyString())).thenReturn(research());
        when(agents.budget(any(), anyString())).thenReturn(budgetWithin());
        when(agents.itinerary(any(), anyString())).thenReturn(itinerary());
        when(agents.review(any(), anyString())).thenReturn(
                new ReviewResult(false, List.of("Pace too fast"), List.of("Slow down"), "Needs revision"),
                new ReviewResult(true, List.of(), List.of(), "Approved")
        );
        when(supervisor.decide(any(), anyList(), anySet(), anyInt())).thenReturn(
                new SupervisorDecision(NextAction.ITINERARY, "Fix pacing", "Reduce day 1 activities")
        );

        TripResponse response = orchestrator.plan(VALID_REQUEST);

        assertThat(response.status()).isEqualTo(WorkflowStatus.COMPLETED);
        // Only 1 supervisor call for the rejected review; all deterministic transitions bypassed supervisor.
        verify(supervisor, times(1)).decide(any(), anyList(), anySet(), anyInt());
    }

    @Test
    void plan_stopsEarlyOnRepeatedNonProgressingActions() {
        SupervisorAgent supervisor = mock(SupervisorAgent.class);
        TripAgents agents = mock(TripAgents.class);
        DynamicTripOrchestrator orchestrator = new DynamicTripOrchestrator(supervisor, agents, 12);

        when(supervisor.decide(any(), anyList(), anySet(), anyInt()))
                .thenReturn(new SupervisorDecision(NextAction.RESEARCH, "Retry same", "Same instructions"));
        when(agents.research(any(), anyString())).thenReturn(research());

        TripResponse response = orchestrator.plan(VALID_REQUEST);

        assertThat(response.status()).isEqualTo(WorkflowStatus.STOPPED);
        assertThat(response.message()).contains("repeated non-progressing");
        // Step 1 establishes research; steps 2 and 3 make no progress with identical action+instructions -> stop at 3.
        assertThat(response.executionTrace()).hasSize(3);
        verify(supervisor, times(3)).decide(any(), anyList(), anySet(), anyInt());
    }

    @Test
    void plan_enforcesStepTimeoutAndPreservesPartialState() {
        SupervisorAgent supervisor = mock(SupervisorAgent.class);
        TripAgents agents = mock(TripAgents.class);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            DynamicTripOrchestrator orchestrator = new DynamicTripOrchestrator(
                    supervisor, agents, 12, true, true,
                    Duration.ofSeconds(5), Duration.ofMillis(120), pool
            );
            when(agents.research(any(), anyString())).thenReturn(research());
            when(agents.budget(any(), anyString())).thenAnswer(inv -> {
                Thread.sleep(2_000);
                return budgetWithin();
            });

            TripResponse response = orchestrator.plan(VALID_REQUEST);

            assertThat(response.status()).isEqualTo(WorkflowStatus.AGENT_ERROR);
            assertThat(response.message()).contains("timed out");
            assertThat(response.state().research()).isNotNull();
            assertThat(response.state().budget()).isNull();
        }
    }

    @Test
    void plan_retriesTransient5xxErrorAndNeverRetries4xxClientError() {
        SupervisorAgent supervisor = mock(SupervisorAgent.class);
        TripAgents agents = mock(TripAgents.class);
        DynamicTripOrchestrator orchestrator = new DynamicTripOrchestrator(supervisor, agents, 12);

        when(supervisor.decide(any(), anyList(), anySet(), anyInt()))
                .thenThrow(new RuntimeException("HTTP 503: Service Unavailable"))
                .thenReturn(new SupervisorDecision(NextAction.STOP, "Recovered from 503", ""));
        TripResponse recovered = orchestrator.plan(VALID_REQUEST);
        assertThat(recovered.status()).isEqualTo(WorkflowStatus.STOPPED);
        assertThat(recovered.message()).isEqualTo("Recovered from 503");

        reset(supervisor);
        when(supervisor.decide(any(), anyList(), anySet(), anyInt()))
                .thenThrow(new RuntimeException("HTTP 400: Bad Request"));
        TripResponse failed4xx = orchestrator.plan(VALID_REQUEST);
        assertThat(failed4xx.status()).isEqualTo(WorkflowStatus.SUPERVISOR_ERROR);
        verify(supervisor, times(1)).decide(any(), anyList(), anySet(), anyInt());
    }
}
