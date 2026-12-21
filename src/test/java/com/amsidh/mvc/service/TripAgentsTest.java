package com.amsidh.mvc.service;

import com.amsidh.mvc.config.AgentProperties;
import com.amsidh.mvc.dto.*;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.core.io.ByteArrayResource;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class TripAgentsTest {

    private static AgentProperties dummyProperties() {
        ByteArrayResource prompt = new ByteArrayResource("prompt".getBytes(StandardCharsets.UTF_8));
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
}
