package com.amsidh.mvc.service;

import com.amsidh.mvc.config.AgentProperties;
import com.amsidh.mvc.dto.*;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.core.io.ClassPathResource;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TripAgentsTest {

    private static AgentProperties dummyProperties() {
        ClassPathResource prompt = new ClassPathResource("prompts/agent-user.txt");
        AgentProperties.AgentSpec spec = new AgentProperties.AgentSpec(prompt, prompt);
        return new AgentProperties(spec, spec, spec, spec, spec);
    }

    @SuppressWarnings("unchecked")
    private static <T> ChatClient clientReturning(Class<T> type, T result) {
        ChatClient client = mock(ChatClient.class);
        ChatClient.ChatClientRequestSpec reqSpec = mock(ChatClient.ChatClientRequestSpec.class);
        ChatClient.CallResponseSpec callSpec = mock(ChatClient.CallResponseSpec.class);

        when(client.prompt()).thenReturn(reqSpec);
        when(reqSpec.user(any(Consumer.class))).thenReturn(reqSpec);
        when(reqSpec.call()).thenReturn(callSpec);
        when(callSpec.entity(type)).thenReturn(result);
        return client;
    }

    private static ResearchResult sampleResearch() {
        return new ResearchResult(
                List.of(new AccommodationOption("A2", "Mid-range heritage hotel", new BigDecimal("3500"))),
                List.of(
                        new TransportOption("T2", "Private sedan", new BigDecimal("1500"), 4),
                        new TransportOption("T3", "Tempo traveller", new BigDecimal("3200"), 12)
                ),
                List.of(
                        new AttractionOption("AT1", "Amber Fort", "North", new BigDecimal("500"), new BigDecimal("250")),
                        new AttractionOption("AT3", "Jantar Mantar", "Central", new BigDecimal("250"), new BigDecimal("100")),
                        new AttractionOption("AT4", "Hawa Mahal", "Old City", new BigDecimal("200"), new BigDecimal("100"))
                ),
                new BigDecimal("600"),
                new BigDecimal("350"),
                List.of("Unverified INR estimates.")
        );
    }

    @Test
    void budget_calculatesExactTotalsForSoloTrip() {
        BudgetProposal proposal = new BudgetProposal("A2", "T2", List.of("AT1", "AT3", "AT4"), "Selected");
        TripAgents agents = new TripAgents(
                mock(ChatClient.class),
                clientReturning(BudgetProposal.class, proposal),
                mock(ChatClient.class),
                mock(ChatClient.class),
                dummyProperties()
        );

        TripState state = TripState.start(new TripRequest("Jaipur", 3, new BigDecimal("18000"), "Heritage", null, null, null))
                .withResearch(sampleResearch());

        BudgetResult result = agents.budget(state, "Stay under budget");

        assertThat(result.rooms()).isEqualTo(1);
        assertThat(result.vehicles()).isEqualTo(1);
        assertThat(result.accommodationCost()).isEqualByComparingTo("7000"); // 1 room * 2 nights * 3500
        assertThat(result.transportCost()).isEqualByComparingTo("4500");     // 1 vehicle * 3 days * 1500
        assertThat(result.foodCost()).isEqualByComparingTo("1800");          // 1 adult * 3 days * 600
        assertThat(result.activityCost()).isEqualByComparingTo("950");       // 500 + 250 + 200
        assertThat(result.totalCost()).isEqualByComparingTo("14250");
        assertThat(result.withinBudget()).isTrue();
    }

    @Test
    void budget_calculatesFamilyWithSharingToddlerAndOlderChild() {
        BudgetProposal proposal = new BudgetProposal("A2", "T2", List.of("AT1", "AT4"), "Family");
        TripAgents agents = new TripAgents(
                mock(ChatClient.class),
                clientReturning(BudgetProposal.class, proposal),
                mock(ChatClient.class),
                mock(ChatClient.class),
                dummyProperties()
        );

        // 2 adults + 1 child age 4 (sharing, free entry/food) + 1 child age 8 (needs extra room, paying child)
        // rooms = 2, vehicles = 1 (4 pax fits in sedan maxPassengers=4), nights = 2, payingChildren = 1
        TripRequest familyRequest = new TripRequest(
                "Jaipur", 3, new BigDecimal("30000"), "Family friendly",
                2, List.of(new ChildInfo(4, false), new ChildInfo(8, false)), null
        );
        TripState state = TripState.start(familyRequest).withResearch(sampleResearch());

        BudgetResult result = agents.budget(state, "Family trip");

        assertThat(result.rooms()).isEqualTo(2);
        assertThat(result.vehicles()).isEqualTo(1);
        assertThat(result.accommodationCost()).isEqualByComparingTo("14000"); // 2 rooms * 2 nights * 3500
        assertThat(result.transportCost()).isEqualByComparingTo("4500");      // 1 sedan * 3 days * 1500
        assertThat(result.foodCost()).isEqualByComparingTo("4650");           // (2*600 + 1*350) * 3
        assertThat(result.activityCost()).isEqualByComparingTo("1750");       // (2*500 + 1*250) + (2*200 + 1*100)
        assertThat(result.totalCost()).isEqualByComparingTo("24900");
        assertThat(result.withinBudget()).isTrue();
    }

    @Test
    void budget_scalesVehiclesForGroupOfFiveInSedan() {
        BudgetProposal proposal = new BudgetProposal("A2", "T2", List.of("AT1"), "Group");
        TripAgents agents = new TripAgents(
                mock(ChatClient.class),
                clientReturning(BudgetProposal.class, proposal),
                mock(ChatClient.class),
                mock(ChatClient.class),
                dummyProperties()
        );

        // 5 adults -> 3 rooms, 2 sedans (maxPassengers=4), 2 nights
        TripRequest groupRequest = new TripRequest(
                "Jaipur", 3, new BigDecimal("50000"), "Friends", 5, List.of(), null
        );
        TripState state = TripState.start(groupRequest).withResearch(sampleResearch());

        BudgetResult result = agents.budget(state, "Group trip");

        assertThat(result.rooms()).isEqualTo(3);
        assertThat(result.vehicles()).isEqualTo(2);
        assertThat(result.accommodationCost()).isEqualByComparingTo("21000"); // 3 * 2 * 3500
        assertThat(result.transportCost()).isEqualByComparingTo("9000");      // 2 * 3 * 1500
        assertThat(result.foodCost()).isEqualByComparingTo("9000");           // 5 * 600 * 3
        assertThat(result.activityCost()).isEqualByComparingTo("2500");       // 5 * 500
        assertThat(result.totalCost()).isEqualByComparingTo("41500");
        assertThat(result.withinBudget()).isTrue();
    }

    @Test
    void budget_billsZeroNightsForSingleDayTrip() {
        BudgetProposal proposal = new BudgetProposal("A2", "T2", List.of("AT1"), "Day trip");
        TripAgents agents = new TripAgents(
                mock(ChatClient.class),
                clientReturning(BudgetProposal.class, proposal),
                mock(ChatClient.class),
                mock(ChatClient.class),
                dummyProperties()
        );

        TripState state = TripState.start(new TripRequest("Jaipur", 1, new BigDecimal("2600"), "Quick visit", 1, List.of(), null))
                .withResearch(sampleResearch());

        BudgetResult result = agents.budget(state, "");

        assertThat(result.accommodationCost()).isEqualByComparingTo("0");
        assertThat(result.totalCost()).isEqualByComparingTo("2600");
        assertThat(result.withinBudget()).isTrue();
    }

    @Test
    void budget_marksOverBudgetAndRejectsUnknownIds() {
        BudgetProposal overProposal = new BudgetProposal("A2", "T2", List.of("AT1"), "Expensive");
        TripAgents overAgents = new TripAgents(
                mock(ChatClient.class),
                clientReturning(BudgetProposal.class, overProposal),
                mock(ChatClient.class),
                mock(ChatClient.class),
                dummyProperties()
        );
        TripState tightState = TripState.start(new TripRequest("Jaipur", 3, new BigDecimal("5000"), "Tight", 1, List.of(), null))
                .withResearch(sampleResearch());
        assertThat(overAgents.budget(tightState, "").withinBudget()).isFalse();

        BudgetProposal badProposal = new BudgetProposal("A2", "T2", List.of("UNKNOWN"), "Bad");
        TripAgents badAgents = new TripAgents(
                mock(ChatClient.class),
                clientReturning(BudgetProposal.class, badProposal),
                mock(ChatClient.class),
                mock(ChatClient.class),
                dummyProperties()
        );
        assertThatThrownBy(() -> badAgents.budget(tightState, ""))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Unknown attraction ID");
    }

    @Test
    void review_rejectsApprovedReviewWithIssues() {
        ReviewResult inconsistent = new ReviewResult(true, List.of("Unresolved issue"), List.of(), "Summary");
        TripAgents agents = new TripAgents(
                mock(ChatClient.class),
                mock(ChatClient.class),
                mock(ChatClient.class),
                clientReturning(ReviewResult.class, inconsistent),
                dummyProperties()
        );

        TripState state = TripState.start(new TripRequest("Jaipur", 3, new BigDecimal("18000"), "", 1, List.of(), null));
        assertThatThrownBy(() -> agents.review(state, ""))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("approved review cannot contain unresolved issues");
    }

    @Test
    void research_rejectsNullEntity() {
        TripAgents agents = new TripAgents(
                clientReturning(ResearchResult.class, null),
                mock(ChatClient.class),
                mock(ChatClient.class),
                mock(ChatClient.class),
                dummyProperties()
        );

        TripState state = TripState.start(new TripRequest("Jaipur", 3, new BigDecimal("18000"), "", 1, List.of(), null));
        assertThatThrownBy(() -> agents.research(state, ""))
                .isInstanceOf(NullPointerException.class)
                .hasMessageContaining("no structured result");
    }

    @Test
    void research_cachesNormalizedInitialRequestsAndReturnsImmutableResults() {
        ChatClient researchClient = clientReturning(ResearchResult.class, sampleResearch());
        AtomicLong clock = new AtomicLong(0L);
        TripAgents agents = new TripAgents(
                researchClient,
                mock(ChatClient.class),
                mock(ChatClient.class),
                mock(ChatClient.class),
                dummyProperties(),
                true,
                8,
                60,
                5,
                clock::get
        );

        TripState first = TripState.start(new TripRequest("  Jaipur  ", 3, new BigDecimal("18000.00"), "Heritage   Sites", 2, List.of(), null));
        TripState normalized = TripState.start(new TripRequest("jaipur", 3, new BigDecimal("18000"), "heritage sites", 2, List.of(), null));

        ResearchResult r1 = agents.research(first, "Find  options");
        ResearchResult r2 = agents.research(normalized, "find options");

        assertThat(r2).isSameAs(r1);
        assertThat(agents.researchCacheMisses()).isEqualTo(1);
        assertThat(agents.researchCacheHits()).isEqualTo(1);
        assertThat(agents.researchCacheSize()).isEqualTo(1);
        assertThatThrownBy(() -> r1.attractions().clear()).isInstanceOf(UnsupportedOperationException.class);
        verify(researchClient, times(1)).prompt();

        // Revision research (existing research in state) bypasses cache.
        TripState revision = first.withResearch(r1);
        agents.research(revision, "Find cheaper options");
        verify(researchClient, times(2)).prompt();
    }

    @Test
    void research_expiresEntriesAfterTtlAndEvictsLruWhenBounded() {
        ChatClient researchClient = clientReturning(ResearchResult.class, sampleResearch());
        AtomicLong clock = new AtomicLong(0L);
        TripAgents agents = new TripAgents(
                researchClient,
                mock(ChatClient.class),
                mock(ChatClient.class),
                mock(ChatClient.class),
                dummyProperties(),
                true,
                2,
                10,
                5,
                clock::get
        );

        TripState jaipur = TripState.start(new TripRequest("Jaipur", 2, new BigDecimal("10000"), "", 1, null, null));
        TripState goa = TripState.start(new TripRequest("Goa", 2, new BigDecimal("10000"), "", 1, null, null));
        TripState kerala = TripState.start(new TripRequest("Kerala", 2, new BigDecimal("10000"), "", 1, null, null));

        agents.research(jaipur, "");
        agents.research(goa, "");
        assertThat(agents.researchCacheSize()).isEqualTo(2);

        // Touch Jaipur so Goa becomes least recently used.
        agents.research(jaipur, "");
        agents.research(kerala, "");
        assertThat(agents.researchCacheSize()).isEqualTo(2);
        // Jaipur is still cached, Goa was evicted.
        agents.research(jaipur, "");
        assertThat(agents.researchCacheHits()).isEqualTo(2);
        agents.research(goa, "");
        assertThat(agents.researchCacheMisses()).isEqualTo(4);

        // Advance past 10s TTL -> miss and refresh.
        clock.addAndGet(Duration.ofSeconds(11).toNanos());
        agents.research(kerala, "");
        assertThat(agents.researchCacheMisses()).isEqualTo(5);
    }

    @SuppressWarnings("unchecked")
    @Test
    void research_coalescesConcurrentIdenticalRequestsIntoSingleLlmCall() throws Exception {
        ChatClient researchClient = mock(ChatClient.class);
        ChatClient.ChatClientRequestSpec reqSpec = mock(ChatClient.ChatClientRequestSpec.class);
        ChatClient.CallResponseSpec callSpec = mock(ChatClient.CallResponseSpec.class);
        AtomicInteger invocations = new AtomicInteger();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);

        when(researchClient.prompt()).thenReturn(reqSpec);
        when(reqSpec.user(any(Consumer.class))).thenReturn(reqSpec);
        when(reqSpec.call()).thenReturn(callSpec);
        when(callSpec.entity(ResearchResult.class)).thenAnswer(inv -> {
            invocations.incrementAndGet();
            entered.countDown();
            release.await(5, TimeUnit.SECONDS);
            return sampleResearch();
        });

        TripAgents agents = new TripAgents(
                researchClient,
                mock(ChatClient.class),
                mock(ChatClient.class),
                mock(ChatClient.class),
                dummyProperties(),
                true,
                16,
                60,
                5,
                System::nanoTime
        );
        TripState state = TripState.start(new TripRequest("Udaipur", 3, new BigDecimal("20000"), "Lakes", 2, List.of(), null));

        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<ResearchResult> f1 = pool.submit(() -> agents.research(state, "Explore"));
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();

            List<Future<ResearchResult>> waiters = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                waiters.add(pool.submit(() -> agents.research(state, "Explore")));
            }
            // Wait briefly for waiters to register on the in-flight future.
            Thread.sleep(50);
            release.countDown();

            ResearchResult leaderResult = f1.get(5, TimeUnit.SECONDS);
            for (Future<ResearchResult> waiter : waiters) {
                assertThat(waiter.get(5, TimeUnit.SECONDS)).isSameAs(leaderResult);
            }
        }

        assertThat(invocations.get()).isEqualTo(1);
        assertThat(agents.researchCacheMisses()).isEqualTo(1);
        assertThat(agents.researchCoalescedHits()).isGreaterThanOrEqualTo(1);
    }

    @SuppressWarnings("unchecked")
    @Test
    void research_healthyWaiterRecoversWhenLeaderIsInterrupted() throws Exception {
        ChatClient researchClient = mock(ChatClient.class);
        ChatClient.ChatClientRequestSpec reqSpec = mock(ChatClient.ChatClientRequestSpec.class);
        ChatClient.CallResponseSpec callSpec = mock(ChatClient.CallResponseSpec.class);
        AtomicInteger invocations = new AtomicInteger();
        CountDownLatch leaderEntered = new CountDownLatch(1);
        CountDownLatch leaderRelease = new CountDownLatch(1);

        when(researchClient.prompt()).thenReturn(reqSpec);
        when(reqSpec.user(any(Consumer.class))).thenReturn(reqSpec);
        when(reqSpec.call()).thenReturn(callSpec);
        when(callSpec.entity(ResearchResult.class)).thenAnswer(inv -> {
            if (invocations.incrementAndGet() == 1) {
                leaderEntered.countDown();
                try {
                    leaderRelease.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("Leader interrupted", interrupted);
                }
                throw new IllegalStateException("Leader timed out", new InterruptedException("deadline"));
            }
            return sampleResearch();
        });

        TripAgents agents = new TripAgents(
                researchClient,
                mock(ChatClient.class),
                mock(ChatClient.class),
                mock(ChatClient.class),
                dummyProperties(),
                true,
                16,
                60,
                5,
                System::nanoTime
        );
        TripState state = TripState.start(new TripRequest("Mysore", 2, new BigDecimal("12000"), "Palace", 2, List.of(), null));

        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<ResearchResult> leader = pool.submit(() -> agents.research(state, "Explore"));
            assertThat(leaderEntered.await(5, TimeUnit.SECONDS)).isTrue();

            Future<ResearchResult> waiter = pool.submit(() -> agents.research(state, "Explore"));
            Thread.sleep(50);
            leader.cancel(true);

            ResearchResult waiterResult = waiter.get(5, TimeUnit.SECONDS);
            assertThat(waiterResult.attractions()).hasSize(3);
            assertThatThrownBy(() -> waiterResult.attractions().clear())
                    .isInstanceOf(UnsupportedOperationException.class);
        }

        assertThat(invocations.get()).isEqualTo(2);
        assertThat(agents.researchCoalescedHits()).isEqualTo(1);
        assertThat(agents.researchCacheSize()).isEqualTo(1);
        // Subsequent call hits the cache populated by the recovered waiter.
        agents.research(state, "Explore");
        assertThat(invocations.get()).isEqualTo(2);
    }

    @Test
    void researchCacheKey_distinguishesNormalizedFieldsWithoutSeparatorCollisions() {
        TripRequest a = new TripRequest("Jaipur|2", 3, new BigDecimal("10000"), "a", 1, List.of(), null);
        TripRequest b = new TripRequest("Jaipur", 3, new BigDecimal("10000"), "2|a", 1, List.of(), null);
        assertThat(TripAgents.buildResearchCacheKey(a, "")).isNotEqualTo(TripAgents.buildResearchCacheKey(b, ""));
    }

    @Test
    void supervisorPromptHelpers_capOversizedStateAndHistoryPreservingTail() {
        String largeState = "HEAD-" + "x".repeat(15_000) + "-TAIL-REVIEW";
        String cappedState = SupervisorAgent.capStateForPrompt(largeState, 1000);
        assertThat(cappedState.length()).isLessThanOrEqualTo(1000);
        assertThat(cappedState).startsWith("HEAD-").endsWith("-TAIL-REVIEW").contains("truncated");

        String largeHistory = "OLD-" + "y".repeat(5_000) + "-LATEST";
        String cappedHistory = SupervisorAgent.capTailForPrompt(largeHistory, 500);
        assertThat(cappedHistory.length()).isLessThanOrEqualTo(500);
        assertThat(cappedHistory).endsWith("-LATEST").contains("truncated");
    }
}
