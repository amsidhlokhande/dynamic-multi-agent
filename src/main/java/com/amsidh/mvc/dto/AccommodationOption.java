package com.amsidh.mvc.dto;

import java.math.BigDecimal;

public record AccommodationOption(
        String id,
        String description,
        BigDecimal estimatedCostPerNight
) {
}