package com.amsidh.mvc.dto;

import io.swagger.v3.oas.annotations.media.Schema;

import java.math.BigDecimal;
import java.util.List;

@Schema(description = "Input request for planning an INR-budgeted solo, couple, family, or group trip.")
public record TripRequest(
        @Schema(description = "Trip destination city or region (nonblank, max 200 chars).", example = "Jaipur")
        String destination,
        @Schema(description = "Trip length in days (1–14 inclusive; accommodation billed for numberOfDays - 1 nights).", example = "3")
        int numberOfDays,
        @Schema(description = "Maximum total trip budget in INR for the entire party (strictly positive).", example = "35000")
        BigDecimal budget,
        @Schema(description = "Optional travel preferences (max 4000 chars).", example = "Kid-friendly heritage sites, relaxed pace, vegetarian food, mid-range comfort")
        String preferences,
        @Schema(description = "Number of adult travelers (age 18+). Defaults to 1 (solo) if omitted.", example = "2")
        Integer adults,
        @Schema(description = "Optional list of children (age 0–17). Defaults to empty if omitted.")
        List<ChildInfo> children,
        @Schema(description = "Optional explicit room count override (must be >= Java-calculated minimum rooms if provided).", example = "2")
        Integer requestedRooms
) {
    public TripRequest {
        children = DtoLists.immutableCopy(children);
    }

    public int effectiveAdults() {
        return adults == null ? 1 : adults;
    }

    public List<ChildInfo> effectiveChildren() {
        return children == null ? List.of() : children;
    }

    public int totalTravelers() {
        long sum = (long) effectiveAdults() + effectiveChildren().size();
        if (sum > Integer.MAX_VALUE) {
            return Integer.MAX_VALUE;
        }
        if (sum < Integer.MIN_VALUE) {
            return Integer.MIN_VALUE;
        }
        return (int) sum;
    }

    public int payingChildren() {
        return (int) effectiveChildren().stream()
                .filter(child -> child != null && child.age() != null && child.age() >= 5)
                .count();
    }

    public TripType tripType() {
        int adultCount = effectiveAdults();
        List<ChildInfo> childList = effectiveChildren();
        if (adultCount == 1 && childList.isEmpty()) {
            return TripType.SOLO;
        }
        if (!childList.isEmpty()) {
            return TripType.FAMILY;
        }
        if (adultCount == 2) {
            return TripType.COUPLE;
        }
        return TripType.GROUP;
    }
}
