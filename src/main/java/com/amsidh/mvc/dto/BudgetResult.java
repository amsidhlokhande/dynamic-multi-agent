package com.amsidh.mvc.dto;

import java.math.BigDecimal;

public record BudgetResult(
        BudgetProposal proposal,
        int rooms,
        int vehicles,
        BigDecimal accommodationCost,
        BigDecimal transportCost,
        BigDecimal foodCost,
        BigDecimal activityCost,
        BigDecimal totalCost,
        boolean withinBudget
) { }