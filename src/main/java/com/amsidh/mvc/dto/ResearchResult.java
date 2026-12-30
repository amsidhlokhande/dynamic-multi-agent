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
    public ResearchResult {
        accommodationOptions = DtoLists.immutableCopy(accommodationOptions);
        transportOptions = DtoLists.immutableCopy(transportOptions);
        attractions = DtoLists.immutableCopy(attractions);
        assumptions = DtoLists.immutableCopy(assumptions);
    }
}