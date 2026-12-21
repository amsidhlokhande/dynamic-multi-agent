package com.amsidh.mvc.dto;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class TripStateTest {

    private static final TripRequest REQUEST = new TripRequest("Goa", 2, new BigDecimal("8000"), "Beaches", 2, List.of(), null);
    private static final ResearchResult RESEARCH = new ResearchResult(
            List.of(new AccommodationOption("A1", "Stay", new BigDecimal("2000"))),
            List.of(new TransportOption("T1", "Scooter", new BigDecimal("500"), 2)),
            List.of(new AttractionOption("AT1", "Beach", "North", BigDecimal.ZERO, BigDecimal.ZERO)),
            new BigDecimal("600"),
            new BigDecimal("300"),
            List.of("Assumed INR")
    );
    private static final BudgetResult BUDGET = new BudgetResult(
            new BudgetProposal("A1", "T1", List.of("AT1"), "OK"),
            1,
            1,
            new BigDecimal("2000"),
            new BigDecimal("1000"),
            new BigDecimal("2400"),
            BigDecimal.ZERO,
            new BigDecimal("5400"),
            true
    );
    private static final ItineraryResult ITINERARY = new ItineraryResult(
            List.of(
                    new DayPlan(1, List.of("AT1"), "M", "A", "E"),
                    new DayPlan(2, List.of(), "M", "A", "E")
            ),
            "OK"
    );
    private static final ReviewResult REVIEW = new ReviewResult(true, List.of(), List.of(), "Approved");

    @Test
    void withResearch_clearsDownstreamArtifacts() {
        TripState full = TripState.start(REQUEST)
                .withResearch(RESEARCH)
                .withBudget(BUDGET)
                .withItinerary(ITINERARY)
                .withReview(REVIEW);

        TripState updated = full.withResearch(RESEARCH);
        assertThat(updated.research()).isSameAs(RESEARCH);
        assertThat(updated.budget()).isNull();
        assertThat(updated.itinerary()).isNull();
        assertThat(updated.review()).isNull();
    }

    @Test
    void withBudget_clearsItineraryAndReviewOnly() {
        TripState full = TripState.start(REQUEST)
                .withResearch(RESEARCH)
                .withBudget(BUDGET)
                .withItinerary(ITINERARY)
                .withReview(REVIEW);

        TripState updated = full.withBudget(BUDGET);
        assertThat(updated.research()).isSameAs(RESEARCH);
        assertThat(updated.budget()).isSameAs(BUDGET);
        assertThat(updated.itinerary()).isNull();
        assertThat(updated.review()).isNull();
    }

    @Test
    void withItinerary_clearsReviewOnly() {
        TripState full = TripState.start(REQUEST)
                .withResearch(RESEARCH)
                .withBudget(BUDGET)
                .withItinerary(ITINERARY)
                .withReview(REVIEW);

        TripState updated = full.withItinerary(ITINERARY);
        assertThat(updated.research()).isSameAs(RESEARCH);
        assertThat(updated.budget()).isSameAs(BUDGET);
        assertThat(updated.itinerary()).isSameAs(ITINERARY);
        assertThat(updated.review()).isNull();
    }
}
