package com.amsidh.mvc.dto;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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

    @Test
    void start_rejectsNullRequest() {
        assertThatThrownBy(() -> TripState.start(null))
                .isInstanceOf(NullPointerException.class)
                .hasMessageContaining("Trip request");
    }

    @Test
    void dtoLists_defensivelyCopyAndStayImmutable() {
        List<ChildInfo> children = new ArrayList<>(List.of(new ChildInfo(4, false)));
        TripRequest req = new TripRequest("Goa", 2, new BigDecimal("8000"), "", 2, children, null);
        children.add(new ChildInfo(9, false));
        assertThat(req.children()).hasSize(1);
        assertThatThrownBy(() -> req.children().add(new ChildInfo(6, false)))
                .isInstanceOf(UnsupportedOperationException.class);

        List<AccommodationOption> accs = new ArrayList<>(RESEARCH.accommodationOptions());
        List<TransportOption> trns = new ArrayList<>(RESEARCH.transportOptions());
        List<AttractionOption> attrs = new ArrayList<>(RESEARCH.attractions());
        List<String> assumptions = new ArrayList<>(List.of("Assumed INR"));
        ResearchResult research = new ResearchResult(accs, trns, attrs, new BigDecimal("600"), new BigDecimal("300"), assumptions);
        accs.clear();
        trns.clear();
        attrs.clear();
        assumptions.clear();
        assertThat(research.accommodationOptions()).hasSize(1);
        assertThat(research.transportOptions()).hasSize(1);
        assertThat(research.attractions()).hasSize(1);
        assertThat(research.assumptions()).hasSize(1);
        assertThatThrownBy(() -> research.assumptions().add("extra"))
                .isInstanceOf(UnsupportedOperationException.class);

        List<String> propIds = new ArrayList<>(List.of("AT1"));
        BudgetProposal proposal = new BudgetProposal("A1", "T1", propIds, "OK");
        propIds.clear();
        assertThat(proposal.attractionIds()).containsExactly("AT1");
        assertThatThrownBy(() -> proposal.attractionIds().add("AT2"))
                .isInstanceOf(UnsupportedOperationException.class);

        List<String> dayIds = new ArrayList<>(List.of("AT1"));
        DayPlan day = new DayPlan(1, dayIds, "M", "A", "E");
        dayIds.clear();
        assertThat(day.attractionIds()).containsExactly("AT1");
        assertThatThrownBy(() -> day.attractionIds().add("AT2"))
                .isInstanceOf(UnsupportedOperationException.class);

        List<DayPlan> days = new ArrayList<>(List.of(day));
        ItineraryResult itinerary = new ItineraryResult(days, "OK");
        days.clear();
        assertThat(itinerary.days()).hasSize(1);
        assertThatThrownBy(() -> itinerary.days().add(day))
                .isInstanceOf(UnsupportedOperationException.class);

        List<String> issues = new ArrayList<>(List.of("Issue"));
        List<String> recs = new ArrayList<>(List.of("Rec"));
        ReviewResult review = new ReviewResult(false, issues, recs, "Revise");
        issues.clear();
        recs.clear();
        assertThat(review.issues()).containsExactly("Issue");
        assertThat(review.recommendations()).containsExactly("Rec");
        assertThatThrownBy(() -> review.issues().add("Another"))
                .isInstanceOf(UnsupportedOperationException.class);

        List<WorkflowStep> trace = new ArrayList<>(List.of(new WorkflowStep(1, NextAction.STOP, "Done", "")));
        TripResponse response = new TripResponse(WorkflowStatus.STOPPED, "Done", TripState.start(req), trace);
        trace.clear();
        assertThat(response.executionTrace()).hasSize(1);
        assertThatThrownBy(() -> response.executionTrace().add(new WorkflowStep(2, NextAction.FINISH, "", "")))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void dtoLists_preserveNullListsAndNullElementsWithoutThrowing() {
        List<ChildInfo> childrenWithNull = new ArrayList<>(Arrays.asList(new ChildInfo(4, false), null));
        TripRequest req = new TripRequest("Goa", 2, new BigDecimal("8000"), "", 2, childrenWithNull, null);
        childrenWithNull.clear();
        assertThat(req.children()).containsExactly(new ChildInfo(4, false), null);
        assertThatThrownBy(() -> req.children().add(null))
                .isInstanceOf(UnsupportedOperationException.class);

        ItineraryResult nullDays = new ItineraryResult(null, "Missing");
        assertThat(nullDays.days()).isNull();

        List<DayPlan> daysWithNull = new ArrayList<>(Arrays.asList((DayPlan) null));
        ItineraryResult itineraryWithNullElement = new ItineraryResult(daysWithNull, "Null day");
        assertThat(itineraryWithNullElement.days()).hasSize(1);
        assertThat(itineraryWithNullElement.days().getFirst()).isNull();
        assertThatThrownBy(() -> itineraryWithNullElement.days().add(null))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void tripRequest_totalTravelersGuardsAgainstIntOverflow() {
        TripRequest huge = new TripRequest(
                "Goa", 2, new BigDecimal("8000"), "",
                Integer.MAX_VALUE, List.of(new ChildInfo(4, false)), null
        );
        assertThat(huge.totalTravelers()).isEqualTo(Integer.MAX_VALUE);
    }
}
