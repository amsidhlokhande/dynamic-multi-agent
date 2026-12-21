package com.amsidh.mvc.service;

import com.amsidh.mvc.config.AgentProperties;
import com.amsidh.mvc.dto.*;
import com.amsidh.mvc.util.TripChecks;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;

@Component
public class TripAgents {

    private final ChatClient researchClient;
    private final ChatClient budgetClient;
    private final ChatClient itineraryClient;
    private final ChatClient reviewClient;
    private final AgentProperties agentProperties;

    public TripAgents(
            @Qualifier("researchClient")
            ChatClient researchClient,

            @Qualifier("budgetClient")
            ChatClient budgetClient,

            @Qualifier("itineraryClient")
            ChatClient itineraryClient,

            @Qualifier("reviewClient")
            ChatClient reviewClient,

            AgentProperties agentProperties
    ) {
        this.researchClient = researchClient;
        this.budgetClient = budgetClient;
        this.itineraryClient = itineraryClient;
        this.reviewClient = reviewClient;
        this.agentProperties = agentProperties;
    }

    public ResearchResult research(
            TripState state,
            String instructions
    ) {
        ResearchResult result = required(
                researchClient.prompt()
                        .user(userSpec -> configureUserPrompt(
                                userSpec,
                                agentProperties.research(),
                                state,
                                instructions
                        ))
                        .call()
                        .entity(ResearchResult.class)
        );

        TripChecks.validateResearch(result);

        return result;
    }

    public BudgetResult budget(
            TripState state,
            String instructions
    ) {
        ResearchResult research = Objects.requireNonNull(
                state.research(),
                "Research is required before budgeting."
        );

        BudgetProposal proposal = required(
                budgetClient.prompt()
                        .user(userSpec -> configureUserPrompt(
                                userSpec,
                                agentProperties.budget(),
                                state,
                                instructions
                        ))
                        .call()
                        .entity(BudgetProposal.class)
        );

        List<String> attractionIds = proposal.attractionIds();

        if (attractionIds == null
                || attractionIds.isEmpty()
                || attractionIds.stream().anyMatch(
                id -> id == null || id.isBlank()
        )
                || new HashSet<>(attractionIds).size()
                != attractionIds.size()) {
            throw new IllegalArgumentException(
                    "Budget attraction IDs must be nonempty and unique."
            );
        }

        AccommodationOption accommodationOption =
                research.accommodationOptions().stream()
                        .filter(option -> option.id().equals(
                                proposal.accommodationId()
                        ))
                        .findFirst()
                        .orElseThrow(() -> new IllegalArgumentException(
                                "Unknown accommodation ID: "
                                        + TripChecks.sanitizeForLog(proposal.accommodationId())
                        ));

        TransportOption transportOption =
                research.transportOptions().stream()
                        .filter(option -> option.id().equals(
                                proposal.transportId()
                        ))
                        .findFirst()
                        .orElseThrow(() -> new IllegalArgumentException(
                                "Unknown transport ID: "
                                        + TripChecks.sanitizeForLog(proposal.transportId())
                        ));

        int days = state.request().numberOfDays();
        if (days < 1) {
            throw new IllegalArgumentException(
                    "Number of days must be at least 1."
            );
        }
        int nights = days - 1;
        int adults = state.request().effectiveAdults();
        int payingChildren = state.request().payingChildren();
        int rooms = TripChecks.calculateRooms(state.request());
        int vehicles = TripChecks.calculateVehicles(state.request(), transportOption);

        BigDecimal accommodationCost = accommodationOption
                .estimatedCostPerNight()
                .multiply(BigDecimal.valueOf(rooms))
                .multiply(BigDecimal.valueOf(nights));

        BigDecimal transportCost = transportOption
                .estimatedCostPerDay()
                .multiply(BigDecimal.valueOf(vehicles))
                .multiply(BigDecimal.valueOf(days));

        BigDecimal dailyFoodCost = research
                .estimatedFoodCostPerDay()
                .multiply(BigDecimal.valueOf(adults))
                .add(research
                        .estimatedChildFoodCostPerDay()
                        .multiply(BigDecimal.valueOf(payingChildren)));
        BigDecimal foodCost = dailyFoodCost.multiply(BigDecimal.valueOf(days));

        BigDecimal activityCost = BigDecimal.ZERO;

        for (String id : attractionIds) {
            AttractionOption attraction =
                    research.attractions().stream()
                            .filter(option -> option.id().equals(id))
                            .findFirst()
                            .orElseThrow(() ->
                                    new IllegalArgumentException(
                                            "Unknown attraction ID: " + TripChecks.sanitizeForLog(id)
                                    )
                            );

            BigDecimal attractionTotal = attraction
                    .estimatedEntryCost()
                    .multiply(BigDecimal.valueOf(adults))
                    .add(attraction
                            .estimatedChildEntryCost()
                            .multiply(BigDecimal.valueOf(payingChildren)));
            activityCost = activityCost.add(attractionTotal);
        }

        BigDecimal totalCost = accommodationCost
                .add(transportCost)
                .add(foodCost)
                .add(activityCost);

        BigDecimal budgetLimit = Objects.requireNonNull(
                state.request().budget(),
                "Trip budget is required."
        );
        boolean withinBudget = totalCost.compareTo(budgetLimit) <= 0;

        return new BudgetResult(
                proposal,
                rooms,
                vehicles,
                accommodationCost,
                transportCost,
                foodCost,
                activityCost,
                totalCost,
                withinBudget
        );
    }

    public ItineraryResult itinerary(
            TripState state,
            String instructions
    ) {
        return required(
                itineraryClient.prompt()
                        .user(userSpec -> configureUserPrompt(
                                userSpec,
                                agentProperties.itinerary(),
                                state,
                                instructions
                        ))
                        .call()
                        .entity(ItineraryResult.class)
        );
    }

    public ReviewResult review(
            TripState state,
            String instructions
    ) {
        ReviewResult result = required(
                reviewClient.prompt()
                        .user(userSpec -> configureUserPrompt(
                                userSpec,
                                agentProperties.review(),
                                state,
                                instructions
                        ))
                        .call()
                        .entity(ReviewResult.class)
        );

        if (result.issues() == null
                || result.recommendations() == null
                || result.summary() == null
                || result.summary().isBlank()) {
            throw new IllegalArgumentException(
                    "Review result is incomplete."
            );
        }

        if (result.valid() && !result.issues().isEmpty()) {
            throw new IllegalArgumentException(
                    "An approved review cannot contain unresolved issues."
            );
        }

        return result;
    }

    private void configureUserPrompt(
            ChatClient.PromptUserSpec userSpec,
            AgentProperties.AgentSpec agentSpec,
            TripState state,
            String instructions
    ) {
        userSpec.text(agentSpec.userPrompt(), StandardCharsets.UTF_8)
                .param("partySummary", TripChecks.partySummary(state.request()))
                .param("state", TripChecks.compactState(state))
                .param("itineraryIssues", TripChecks.itineraryIssues(state))
                .param("instructions", TripChecks.sanitizeForPrompt(instructions, 1000));
    }

    private <T> T required(T result) {
        return Objects.requireNonNull(
                result,
                "Agent returned no structured result."
        );
    }
}
