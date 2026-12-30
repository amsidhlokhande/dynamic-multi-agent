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
    public static final int MAX_DESTINATION_LENGTH = 200;
    public static final int MAX_PREFERENCES_LENGTH = 4000;
    public static final int MIN_DAYS = 1;
    public static final int MAX_DAYS = 14;
    public static final int MIN_ADULTS = 1;
    public static final int MAX_ADULTS = 50;
    public static final int MAX_CHILDREN = 50;
    public static final int MIN_CHILD_AGE = 0;
    public static final int MAX_CHILD_AGE = 17;
    public static final int MAX_ROOMS = 50;
    private static final int MAX_RAW_MONETARY_SCALE = 100;
    private static final int MAX_PROMPT_FIELD_LENGTH = 500;
    private static final int MAX_LOG_LENGTH = 500;
    private static final Pattern CONTROL_AND_BIDI_CHARS = Pattern.compile("[\\u0000-\\u001F\\u007F-\\u009F\\u2028\\u2029\\u202A-\\u202E\\u2066-\\u2069]");
    private static final Pattern PREFERENCES_FORBIDDEN_CHARS = Pattern.compile("[\\u0000-\\u0008\\u000B\\u000C\\u000E-\\u001F\\u007F-\\u009F\\u2028\\u2029\\u202A-\\u202E\\u2066-\\u2069]");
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
            require(!blank(option.description()), "Accommodation description must not be blank.");
            nonnegative(option.estimatedCostPerNight());
        }

        Set<String> transportIds = new HashSet<>();

        for (TransportOption option : result.transportOptions()) {
            require(option != null, "Null transport option.");
            uniqueId(option.id(), transportIds);
            require(!blank(option.description()), "Transport description must not be blank.");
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
            require(!blank(option.name()), "Attraction name must not be blank.");
            nonnegative(option.estimatedEntryCost());
            nonnegative(option.estimatedChildEntryCost());
        }

        nonnegative(result.estimatedFoodCostPerDay());
        nonnegative(result.estimatedChildFoodCostPerDay());

        require(
                result.assumptions() != null,
                "Research assumptions are missing."
        );
        for (String assumption : result.assumptions()) {
            require(assumption != null, "Research assumptions must not contain null entries.");
        }
    }

    public static List<String> validateRequest(TripRequest request) {
        if (request == null) {
            return List.of("Request body is required.");
        }

        List<String> errors = new ArrayList<>();

        if (blank(request.destination())) {
            errors.add("Destination is required and must not be blank.");
        } else {
            if (request.destination().length() > MAX_DESTINATION_LENGTH) {
                errors.add("Destination must be at most " + MAX_DESTINATION_LENGTH + " characters.");
            }
            if (containsControlChars(request.destination())) {
                errors.add("Destination must not contain control or bidirectional characters.");
            }
        }

        if (request.numberOfDays() < MIN_DAYS || request.numberOfDays() > MAX_DAYS) {
            errors.add("numberOfDays must be between " + MIN_DAYS + " and " + MAX_DAYS + ".");
        }

        if (!isWithinMonetaryBounds(request.budget(), false)) {
            errors.add("budget must be a positive INR amount up to "
                    + MAX_MONETARY_AMOUNT + " with at most " + MAX_MONETARY_SCALE + " decimal places.");
        }

        if (request.preferences() != null) {
            if (request.preferences().length() > MAX_PREFERENCES_LENGTH) {
                errors.add("preferences must be at most " + MAX_PREFERENCES_LENGTH + " characters.");
            }
            if (hasControlCharsInPreferences(request.preferences())) {
                errors.add("preferences must not contain control or bidirectional characters.");
            }
        }

        int adults = request.effectiveAdults();
        boolean adultsValid = adults >= MIN_ADULTS && adults <= MAX_ADULTS;
        if (!adultsValid) {
            errors.add("adults must be between " + MIN_ADULTS + " and " + MAX_ADULTS + ".");
        }

        List<ChildInfo> children = request.effectiveChildren();
        boolean childrenValid = children.size() <= MAX_CHILDREN;
        if (!childrenValid) {
            errors.add("children must contain at most " + MAX_CHILDREN + " entries.");
        }
        for (int i = 0; i < children.size(); i++) {
            ChildInfo child = children.get(i);
            if (child == null || child.age() == null
                    || child.age() < MIN_CHILD_AGE || child.age() > MAX_CHILD_AGE) {
                childrenValid = false;
                errors.add("children[" + i + "].age must be between "
                        + MIN_CHILD_AGE + " and " + MAX_CHILD_AGE + ".");
            }
        }

        if (request.requestedRooms() != null) {
            if (request.requestedRooms() > MAX_ROOMS) {
                errors.add("requestedRooms must be at most " + MAX_ROOMS + ".");
            }
            if (adultsValid && childrenValid) {
                int minRooms = calculateMinimumRooms(request);
                if (request.requestedRooms() < minRooms) {
                    errors.add("requestedRooms must be between " + minRooms
                            + " (minimum required for this party) and " + MAX_ROOMS + ".");
                }
            } else if (request.requestedRooms() < 1) {
                errors.add("requestedRooms must be at least 1.");
            }
        }

        return List.copyOf(errors);
    }

    public static List<String> itineraryIssues(TripState state) {
        if (state == null) {
            return List.of("Trip state is missing.");
        }
        if (state.request() == null) {
            return List.of("Trip request is missing.");
        }

        List<String> issues = new ArrayList<>();

        if (state.budget() == null) {
            issues.add("Budget is missing.");
            return List.copyOf(issues);
        }

        boolean overBudget = !state.budget().withinBudget()
                || (state.budget().totalCost() != null
                && state.request().budget() != null
                && state.budget().totalCost().compareTo(state.request().budget()) > 0);
        if (overBudget) {
            issues.add("Calculated cost exceeds the user's budget.");
        }

        if (state.itinerary() == null
                || state.itinerary().days() == null) {
            issues.add("Itinerary is missing.");
            return List.copyOf(issues);
        }

        int expectedDays = state.request().numberOfDays();
        if (expectedDays < 1) {
            issues.add("Trip duration must be at least 1 day.");
            return List.copyOf(issues);
        }

        List<DayPlan> days = state.itinerary().days();

        if (days.size() != expectedDays) {
            issues.add("Itinerary must contain exactly "
                    + expectedDays + " days.");
        }

        Set<Integer> dayNumbers = new HashSet<>();
        Set<String> scheduledAttractions = new HashSet<>();
        boolean reportedInvalidDay = false;
        boolean reportedInvalidAttraction = false;

        for (DayPlan day : days) {
            if (day == null) {
                issues.add("Itinerary contains a null day.");
                continue;
            }

            if (day.day() < 1
                    || day.day() > expectedDays
                    || !dayNumbers.add(day.day())) {
                if (!reportedInvalidDay) {
                    issues.add("Day numbers must be unique and within 1.."
                            + expectedDays + ".");
                    reportedInvalidDay = true;
                }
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
                    if (!reportedInvalidAttraction) {
                        issues.add(
                                "Attraction IDs must be nonblank "
                                        + "and scheduled only once."
                        );
                        reportedInvalidAttraction = true;
                    }
                }
            }
        }

        if (state.budget().proposal() == null
                || state.budget().proposal().attractionIds() == null) {
            issues.add("Budget proposal attraction IDs are missing.");
            return List.copyOf(issues);
        }

        Set<String> selectedAttractions = new HashSet<>();
        boolean proposalHasBlank = false;
        for (String id : state.budget().proposal().attractionIds()) {
            if (blank(id)) {
                proposalHasBlank = true;
            } else {
                selectedAttractions.add(id);
            }
        }
        if (proposalHasBlank) {
            issues.add("Budget proposal attraction IDs must be nonblank.");
        }

        if (!scheduledAttractions.equals(selectedAttractions)) {
            issues.add(
                    "Scheduled attractions must exactly match "
                            + "the budget proposal."
            );
        }

        if (state.research() != null && state.research().attractions() != null) {
            Set<String> knownAttractions = new HashSet<>();
            for (AttractionOption option : state.research().attractions()) {
                if (option != null && !blank(option.id())) {
                    knownAttractions.add(option.id());
                }
            }
            if (!knownAttractions.containsAll(scheduledAttractions)) {
                issues.add("Scheduled attractions contain unknown IDs not found in research.");
            }
        }

        return List.copyOf(issues);
    }

    public static boolean isBudgetConsistent(BudgetResult budget, BigDecimal maxBudget) {
        if (budget == null || maxBudget == null || budget.proposal() == null) {
            return false;
        }
        if (budget.rooms() < 1 || budget.vehicles() < 1) {
            return false;
        }
        BigDecimal acc = budget.accommodationCost();
        BigDecimal trn = budget.transportCost();
        BigDecimal food = budget.foodCost();
        BigDecimal act = budget.activityCost();
        BigDecimal total = budget.totalCost();
        if (acc == null || trn == null || food == null || act == null || total == null) {
            return false;
        }
        if (acc.signum() < 0 || trn.signum() < 0 || food.signum() < 0
                || act.signum() < 0 || total.signum() < 0) {
            return false;
        }
        BigDecimal expectedTotal = acc.add(trn).add(food).add(act);
        if (expectedTotal.compareTo(total) != 0) {
            return false;
        }
        return budget.withinBudget() == (total.compareTo(maxBudget) <= 0);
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
        require(request != null, "Trip request is required.");
        int adults = request.effectiveAdults();
        require(adults >= MIN_ADULTS, "Number of adults must be at least 1.");
        int adultRooms = adults / 2 + (adults & 1);

        int sharingUnder5 = 0;
        int separateChildren = 0;
        for (ChildInfo child : request.effectiveChildren()) {
            int age = Objects.requireNonNull(
                    Objects.requireNonNull(child, "Child entry must not be null.").age(),
                    "Child age is required."
            );
            require(
                    age >= MIN_CHILD_AGE && age <= MAX_CHILD_AGE,
                    "Child age must be between " + MIN_CHILD_AGE + " and " + MAX_CHILD_AGE + "."
            );
            if (age < 5 && !child.separateAccommodation()) {
                sharingUnder5++;
            } else {
                separateChildren++;
            }
        }

        int overflowUnder5 = Math.max(0, sharingUnder5 - adultRooms);
        long extraRooms = ((long) separateChildren + overflowUnder5 + 1L) / 2L;
        return Math.toIntExact(adultRooms + extraRooms);
    }

    public static int calculateRooms(TripRequest request) {
        int minRooms = calculateMinimumRooms(request);
        if (request.requestedRooms() == null) {
            return minRooms;
        }
        return Math.max(minRooms, request.requestedRooms());
    }

    public static int calculateVehicles(TripRequest request, TransportOption transport) {
        require(request != null, "Trip request is required.");
        require(transport != null, "Transport option is required.");
        int totalTravelers = request.totalTravelers();
        require(totalTravelers >= 1, "Total travelers must be at least 1.");
        int capacity = transport.maxPassengers();
        require(capacity >= 1, "Transport maxPassengers must be at least 1.");
        return Math.toIntExact(((long) totalTravelers + capacity - 1L) / capacity);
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
        if (value == null || value.isEmpty() || maxLength <= 0) {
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

    public static boolean hasControlCharsInPreferences(String value) {
        return value != null && PREFERENCES_FORBIDDEN_CHARS.matcher(value).find();
    }

    /**
     * Compact, token-efficient representation of {@link TripState} for LLM prompts.
     */
    public static String compactState(TripState state) {
        if (state == null) {
            return "state: null\n";
        }
        StringBuilder sb = new StringBuilder();
        TripRequest req = state.request();
        if (req == null) {
            sb.append("request: null\n");
        } else {
            sb.append("request: dest=").append(sanitizeForPrompt(req.destination(), MAX_DESTINATION_LENGTH))
                    .append(", days=").append(req.numberOfDays())
                    .append(", budgetINR=").append(req.budget())
                    .append(", prefs=").append(sanitizeForPrompt(req.preferences(), MAX_PREFERENCES_LENGTH))
                    .append('\n');
        }

        ResearchResult research = state.research();
        if (research != null) {
            sb.append("research:\n");
            sb.append("  accommodations: ");
            if (research.accommodationOptions() != null) {
                research.accommodationOptions().forEach(a -> {
                    if (a == null) {
                        sb.append("[null] ");
                        return;
                    }
                    sb.append('[')
                            .append(sanitizeForPrompt(a.id(), 100)).append(": ").append(sanitizeForPrompt(a.description(), MAX_PROMPT_FIELD_LENGTH))
                            .append(" @").append(a.estimatedCostPerNight()).append("/room/night] ");
                });
            }
            sb.append("\n  transports: ");
            if (research.transportOptions() != null) {
                research.transportOptions().forEach(t -> {
                    if (t == null) {
                        sb.append("[null] ");
                        return;
                    }
                    sb.append('[')
                            .append(sanitizeForPrompt(t.id(), 100)).append(": ").append(sanitizeForPrompt(t.description(), MAX_PROMPT_FIELD_LENGTH))
                            .append(" @").append(t.estimatedCostPerDay()).append("/veh/day, maxPax=").append(t.maxPassengers()).append("] ");
                });
            }
            sb.append("\n  attractions: ");
            if (research.attractions() != null) {
                research.attractions().forEach(at -> {
                    if (at == null) {
                        sb.append("[null] ");
                        return;
                    }
                    sb.append('[')
                            .append(sanitizeForPrompt(at.id(), 100)).append(": ").append(sanitizeForPrompt(at.name(), 200))
                            .append(" (").append(sanitizeForPrompt(at.area(), 150)).append(") adult=")
                            .append(at.estimatedEntryCost()).append(", child=").append(at.estimatedChildEntryCost()).append("] ");
                });
            }
            sb.append("\n  foodPerDay: adult=").append(research.estimatedFoodCostPerDay())
                    .append(", child(5+)=").append(research.estimatedChildFoodCostPerDay());
            sb.append("\n  assumptions: ").append(sanitizeForPrompt(String.valueOf(research.assumptions()), 1000)).append('\n');
        } else {
            sb.append("research: null\n");
        }

        BudgetResult budget = state.budget();
        if (budget != null) {
            BudgetProposal p = budget.proposal();
            if (p == null) {
                sb.append("budget: proposal=null");
            } else {
                sb.append("budget: acc=").append(sanitizeForPrompt(p.accommodationId(), 100))
                        .append(", trn=").append(sanitizeForPrompt(p.transportId(), 100))
                        .append(", attr=").append(sanitizeForPrompt(String.valueOf(p.attractionIds()), MAX_PROMPT_FIELD_LENGTH));
            }
            sb.append(", rooms=").append(budget.rooms())
                    .append(", vehicles=").append(budget.vehicles())
                    .append(", accCost=").append(budget.accommodationCost())
                    .append(", trnCost=").append(budget.transportCost())
                    .append(", foodCost=").append(budget.foodCost())
                    .append(", actCost=").append(budget.activityCost())
                    .append(", total=").append(budget.totalCost())
                    .append(", withinBudget=").append(budget.withinBudget())
                    .append(", explanation=").append(p == null ? "" : sanitizeForPrompt(p.explanation(), MAX_PROMPT_FIELD_LENGTH)).append('\n');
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
            if (step == null) {
                continue;
            }
            sb.append('#').append(step.step()).append(' ')
                    .append(step.action()).append(": ")
                    .append(sanitizeForPrompt(step.reason(), 300)).append('\n');
        }
        String result = sb.toString().trim();
        return result.isEmpty() ? "none" : result;
    }

    public static boolean complete(TripState state) {
        return state != null
                && state.request() != null
                && state.research() != null
                && state.budget() != null
                && state.budget().withinBudget()
                && state.budget().totalCost() != null
                && state.request().budget() != null
                && state.budget().totalCost().compareTo(state.request().budget()) <= 0
                && itineraryIssues(state).isEmpty()
                && state.review() != null
                && state.review().valid()
                && state.review().issues() != null
                && state.review().issues().isEmpty();
    }

    private static void uniqueId(String id, Set<String> seen) {
        require(
                !blank(id) && seen.add(id.trim()),
                "Option IDs must be nonblank and unique within their category."
        );
    }

    public static boolean isWithinMonetaryBounds(BigDecimal value, boolean allowZero) {
        if (value == null) {
            return false;
        }
        int signum = value.signum();
        if (signum < 0) {
            return false;
        }
        if (signum == 0) {
            return allowZero;
        }
        long rawScale = value.scale();
        if (rawScale > MAX_RAW_MONETARY_SCALE || rawScale < -MAX_RAW_MONETARY_SCALE) {
            return false;
        }
        long integerDigits = (long) value.precision() - rawScale;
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