package com.amsidh.mvc.service;

import com.amsidh.mvc.dto.*;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.util.List;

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

        TripResponse response = orchestrator.plan(VALID_REQUEST);

        assertThat(response.status()).isEqualTo(WorkflowStatus.STOPPED);
        assertThat(response.message()).isEqualTo("Recovered");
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
}
