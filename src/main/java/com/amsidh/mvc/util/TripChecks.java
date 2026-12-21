package com.amsidh.mvc.util;

import com.amsidh.mvc.dto.*;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

public final class TripChecks {

    public static final BigDecimal MAX_MONETARY_AMOUNT = new BigDecimal("100000000");
    public static final int MAX_MONETARY_SCALE = 2;
    private static final int MAX_PROMPT_FIELD_LENGTH = 500;
    private static final int MAX_LOG_LENGTH = 500;
    private static final Pattern CONTROL_AND_BIDI_CHARS = Pattern.compile("[\\u0000-\\u001F\\u007F-\\u009F\\u2028\\u2029\\u202A-\\u202E\\u2066-\\u2069]");
    private static final Pattern WHITESPACE_RUN = Pattern.compile("\\s+");

    private TripChecks() {
    }

    public static void validateResearch(ResearchResult result) {
        require(result != null, "Research result is missing.");

        require(
                result.accommodationOptions() != null
                        && !result.accommodationOptions().isEmpty(),
                "Accommodation options are missing."
        );

        require(
                result.transportOptions() != null
                        && !result.transportOptions().isEmpty(),
                "Transport options are missing."
        );

        require(
                result.attractions() != null
                        && !result.attractions().isEmpty(),
                "Attractions are missing."
        );

        Set<String> accommodationIds = new HashSet<>();

        for (AccommodationOption option : result.accommodationOptions()) {
            require(option != null, "Null accommodation option.");
            uniqueId(option.id(), accommodationIds);
            nonnegative(option.estimatedCostPerNight());
        }

        Set<String> transportIds = new HashSet<>();

        for (TransportOption option : result.transportOptions()) {
            require(option != null, "Null transport option.");
            uniqueId(option.id(), transportIds);
            nonnegative(option.estimatedCostPerDay());
            require(
                    option.maxPassengers() >= 1,
                    "Transport maxPassengers must be at least 1."
            );
        }

        Set<String> attractionIds = new HashSet<>();

        for (AttractionOption option : result.attractions()) {
            require(option != null, "Null attraction option.");
            uniqueId(option.id(), attractionIds);
            nonnegative(option.estimatedEntryCost());
            nonnegative(option.estimatedChildEntryCost());
        }

        nonnegative(result.estimatedFoodCostPerDay());
        nonnegative(result.estimatedChildFoodCostPerDay());

        require(
                result.assumptions() != null,
                "Research assumptions are missing."
        );
    }

    public static List<String> itineraryIssues(TripState state) {
        List<String> issues = new ArrayList<>();

        if (state.budget() == null) {
            issues.add("Budget is missing.");
            return issues;
        }

        if (!state.budget().withinBudget()) {
            issues.add("Calculated cost exceeds the user's budget.");
        }

        if (state.itinerary() == null
                || state.itinerary().days() == null) {
            issues.add("Itinerary is missing.");
            return issues;
        }

        int expectedDays = state.request().numberOfDays();
        List<DayPlan> days = state.itinerary().days();

        if (days.size() != expectedDays) {
            issues.add("Itinerary must contain exactly "
                    + expectedDays + " days.");
        }

        Set<Integer> dayNumbers = new HashSet<>();
        Set<String> scheduledAttractions = new HashSet<>();

        for (DayPlan day : days) {
            if (day == null) {
                issues.add("Itinerary contains a null day.");
                continue;
            }

            if (day.day() < 1
                    || day.day() > expectedDays
                    || !dayNumbers.add(day.day())) {
                issues.add("Day numbers must be unique and within 1.."
                        + expectedDays + ".");
            }

            if (blank(day.morning())
                    || blank(day.afternoon())
                    || blank(day.evening())) {
                issues.add("Day " + day.day()
                        + " must describe morning, afternoon and evening.");
            }

            if (day.attractionIds() == null) {
                issues.add("Day " + day.day()
                        + " has no attraction ID list.");
                continue;
            }

            for (String id : day.attractionIds()) {
                if (blank(id) || !scheduledAttractions.add(id)) {
                    issues.add(
                            "Attraction IDs must be nonblank "
                                    + "and scheduled only once."
                    );
                }
            }
        }

        if (state.budget().proposal() == null
                || state.budget().proposal().attractionIds() == null) {
            issues.add("Budget proposal attraction IDs are missing.");
            return List.copyOf(issues);
        }

        Set<String> selectedAttractions = new HashSet<>(
                state.budget().proposal().attractionIds()
        );

        if (!scheduledAttractions.equals(selectedAttractions)) {
            issues.add(
                    "Scheduled attractions must exactly match "
                            + "the budget proposal."
            );
        }

        return List.copyOf(issues);
    }

    /**
     * Minimum rooms needed under standard occupancy:
     * <ul>
     *   <li>2 adults per room ({@code ceil(adults / 2)}).</li>
     *   <li>One child under age 5 with {@code separateAccommodation=false} may share each adult room.</li>
     *   <li>Any child aged 5+, any child with {@code separateAccommodation=true}, and any overflow under-5
     *       sharing children beyond the adult room count occupy additional rooms (2 per room).</li>
     * </ul>
     */
    public static int calculateMinimumRooms(TripRequest request) {
        int adults = request.effectiveAdults();
        int adultRooms = (adults + 1) / 2;

        int sharingUnder5 = 0;
        int separateChildren = 0;
        for (ChildInfo child : request.effectiveChildren()) {
            int age = Objects.requireNonNull(
                    Objects.requireNonNull(child, "Child entry must not be null.").age(),
                    "Child age is required."
            );
            if (age < 5 && !child.separateAccommodation()) {
                sharingUnder5++;
            } else {
                separateChildren++;
            }
        }

        int overflowUnder5 = Math.max(0, sharingUnder5 - adultRooms);
        int extraRooms = (separateChildren + overflowUnder5 + 1) / 2;
        return adultRooms + extraRooms;
    }

    public static int calculateRooms(TripRequest request) {
        int minRooms = calculateMinimumRooms(request);
        if (request.requestedRooms() == null) {
            return minRooms;
        }
        return Math.max(minRooms, request.requestedRooms());
    }

    public static int calculateVehicles(TripRequest request, TransportOption transport) {
        int totalTravelers = request.totalTravelers();
        int capacity = transport.maxPassengers();
        require(capacity >= 1, "Transport maxPassengers must be at least 1.");
        return (totalTravelers + capacity - 1) / capacity;
    }

    public static String partySummary(TripRequest request) {
        List<ChildInfo> children = request.effectiveChildren();
        int rooms = calculateRooms(request);
        int nights = Math.max(0, request.numberOfDays() - 1);
        String childDetails = children.isEmpty()
                ? "none"
                : children.stream()
                        .map(c -> c.age() + "y (" + (c.age() < 5 && !c.separateAccommodation()
                                ? "sharing room, free entry/food"
                                : (c.age() < 5 ? "separate room requested, free entry/food" : "separate room/bed, paying child")) + ")")
                        .toList()
                        .toString();

        return "TripType=" + request.tripType()
                + ", adults=" + request.effectiveAdults()
                + ", children=" + children.size() + " " + childDetails
                + ", totalTravelers=" + request.totalTravelers()
                + ", payingChildren(age>=5)=" + request.payingChildren()
                + ", roomsRequired=" + rooms
                + ", nights=" + nights;
    }

    public static String sanitizeForPrompt(String value, int maxLength) {
        if (value == null || value.isEmpty()) {
            return "";
        }
        String cleaned = CONTROL_AND_BIDI_CHARS.matcher(value).replaceAll(" ");
        cleaned = cleaned.replace("<", "&lt;").replace(">", "&gt;");
        cleaned = WHITESPACE_RUN.matcher(cleaned).replaceAll(" ").trim();
        if (cleaned.length() > maxLength) {
            return cleaned.substring(0, maxLength) + "...";
        }
        return cleaned;
    }

    public static String sanitizeForLog(Object value) {
        if (value == null) {
            return "null";
        }
        String cleaned = CONTROL_AND_BIDI_CHARS.matcher(String.valueOf(value)).replaceAll(" ");
        if (cleaned.length() > MAX_LOG_LENGTH) {
            return cleaned.substring(0, MAX_LOG_LENGTH) + "...";
        }
        return cleaned;
    }

    public static boolean containsControlChars(String value) {
        return value != null && CONTROL_AND_BIDI_CHARS.matcher(value).find();
    }

    /**
     * Compact, token-efficient representation of {@link TripState} for LLM prompts.
     */
    public static String compactState(TripState state) {
        StringBuilder sb = new StringBuilder();
        TripRequest req = state.request();
        sb.append("request: dest=").append(sanitizeForPrompt(req.destination(), 200))
                .append(", days=").append(req.numberOfDays())
                .append(", budgetINR=").append(req.budget())
                .append(", prefs=").append(sanitizeForPrompt(req.preferences(), 4000))
                .append('\n');

        ResearchResult research = state.research();
        if (research != null) {
            sb.append("research:\n");
            sb.append("  accommodations: ");
            research.accommodationOptions().forEach(a -> sb.append('[')
                    .append(sanitizeForPrompt(a.id(), 100)).append(": ").append(sanitizeForPrompt(a.description(), MAX_PROMPT_FIELD_LENGTH))
                    .append(" @").append(a.estimatedCostPerNight()).append("/room/night] "));
            sb.append("\n  transports: ");
            research.transportOptions().forEach(t -> sb.append('[')
                    .append(sanitizeForPrompt(t.id(), 100)).append(": ").append(sanitizeForPrompt(t.description(), MAX_PROMPT_FIELD_LENGTH))
                    .append(" @").append(t.estimatedCostPerDay()).append("/veh/day, maxPax=").append(t.maxPassengers()).append("] "));
            sb.append("\n  attractions: ");
            research.attractions().forEach(at -> sb.append('[')
                    .append(sanitizeForPrompt(at.id(), 100)).append(": ").append(sanitizeForPrompt(at.name(), 200))
                    .append(" (").append(sanitizeForPrompt(at.area(), 150)).append(") adult=")
                    .append(at.estimatedEntryCost()).append(", child=").append(at.estimatedChildEntryCost()).append("] "));
            sb.append("\n  foodPerDay: adult=").append(research.estimatedFoodCostPerDay())
                    .append(", child(5+)=").append(research.estimatedChildFoodCostPerDay());
            sb.append("\n  assumptions: ").append(sanitizeForPrompt(String.valueOf(research.assumptions()), 1000)).append('\n');
        } else {
            sb.append("research: null\n");
        }

        BudgetResult budget = state.budget();
        if (budget != null) {
            BudgetProposal p = budget.proposal();
            sb.append("budget: acc=").append(sanitizeForPrompt(p.accommodationId(), 100))
                    .append(", trn=").append(sanitizeForPrompt(p.transportId(), 100))
                    .append(", attr=").append(sanitizeForPrompt(String.valueOf(p.attractionIds()), MAX_PROMPT_FIELD_LENGTH))
                    .append(", rooms=").append(budget.rooms())
                    .append(", vehicles=").append(budget.vehicles())
                    .append(", accCost=").append(budget.accommodationCost())
                    .append(", trnCost=").append(budget.transportCost())
                    .append(", foodCost=").append(budget.foodCost())
                    .append(", actCost=").append(budget.activityCost())
                    .append(", total=").append(budget.totalCost())
                    .append(", withinBudget=").append(budget.withinBudget())
                    .append(", explanation=").append(sanitizeForPrompt(p.explanation(), MAX_PROMPT_FIELD_LENGTH)).append('\n');
        } else {
            sb.append("budget: null\n");
        }

        ItineraryResult itinerary = state.itinerary();
        if (itinerary != null) {
            sb.append("itinerary:\n");
            if (itinerary.days() == null) {
                sb.append("  days=null\n");
            } else {
                for (DayPlan d : itinerary.days()) {
                    if (d == null) {
                        sb.append("  null\n");
                        continue;
                    }
                    sb.append("  Day ").append(d.day()).append(" attr=")
                            .append(sanitizeForPrompt(String.valueOf(d.attractionIds()), 200))
                            .append(" | M: ").append(sanitizeForPrompt(d.morning(), MAX_PROMPT_FIELD_LENGTH))
                            .append(" | A: ").append(sanitizeForPrompt(d.afternoon(), MAX_PROMPT_FIELD_LENGTH))
                            .append(" | E: ").append(sanitizeForPrompt(d.evening(), MAX_PROMPT_FIELD_LENGTH)).append('\n');
                }
            }
            sb.append("  explanation: ").append(sanitizeForPrompt(itinerary.explanation(), MAX_PROMPT_FIELD_LENGTH)).append('\n');
        } else {
            sb.append("itinerary: null\n");
        }

        ReviewResult review = state.review();
        if (review != null) {
            sb.append("review: valid=").append(review.valid())
                    .append(", issues=").append(sanitizeForPrompt(String.valueOf(review.issues()), 1000))
                    .append(", recs=").append(sanitizeForPrompt(String.valueOf(review.recommendations()), 1000))
                    .append(", summary=").append(sanitizeForPrompt(review.summary(), MAX_PROMPT_FIELD_LENGTH)).append('\n');
        } else {
            sb.append("review: null\n");
        }
        return sb.toString();
    }

    /**
     * Compact history summary to keep supervisor prompts well within free-tier TPM limits.
     */
    public static String compactHistory(List<WorkflowStep> history) {
        if (history == null || history.isEmpty()) {
            return "none";
        }
        StringBuilder sb = new StringBuilder();
        for (WorkflowStep step : history) {
            sb.append('#').append(step.step()).append(' ')
                    .append(step.action()).append(": ")
                    .append(sanitizeForPrompt(step.reason(), 300)).append('\n');
        }
        return sb.toString().trim();
    }

    public static boolean complete(TripState state) {
        return state.research() != null
                && state.budget() != null
                && state.budget().withinBudget()
                && itineraryIssues(state).isEmpty()
                && state.review() != null
                && state.review().valid()
                && state.review().issues() != null
                && state.review().issues().isEmpty();
    }

    private static void uniqueId(String id, Set<String> seen) {
        require(
                !blank(id) && seen.add(id),
                "Option IDs must be nonblank and unique within their category."
        );
    }

    public static boolean isWithinMonetaryBounds(BigDecimal value, boolean allowZero) {
        if (value == null) {
            return false;
        }
        if (allowZero ? value.signum() < 0 : value.signum() <= 0) {
            return false;
        }
        long integerDigits = (long) value.precision() - value.scale();
        if (integerDigits > 9) {
            return false;
        }
        if (value.stripTrailingZeros().scale() > MAX_MONETARY_SCALE) {
            return false;
        }
        return value.compareTo(MAX_MONETARY_AMOUNT) <= 0;
    }

    private static void nonnegative(BigDecimal value) {
        require(
                isWithinMonetaryBounds(value, true),
                "Estimated costs must be present, nonnegative, have at most 2 decimals, and be <= "
                        + MAX_MONETARY_AMOUNT + "."
        );
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new IllegalArgumentException(message);
        }
    }
}