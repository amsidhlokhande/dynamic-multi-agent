package com.amsidh.mvc.dto;

import java.math.BigDecimal;
import java.util.List;

public record ResearchResult(
        List<AccommodationOption> accommodationOptions,
        List<TransportOption> transportOptions,
        List<AttractionOption> attractions,
        BigDecimal estimatedFoodCostPerDay,
        BigDecimal estimatedChildFoodCostPerDay,
        List<String> assumptions
) {
}