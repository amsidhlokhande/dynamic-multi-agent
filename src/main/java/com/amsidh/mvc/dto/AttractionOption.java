package com.amsidh.mvc.dto;

import java.math.BigDecimal;

public record AttractionOption(
        String id,
        String name,
        String area,
        BigDecimal estimatedEntryCost,
        BigDecimal estimatedChildEntryCost
) { }