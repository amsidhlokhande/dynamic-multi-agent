package com.amsidh.mvc.dto;

import java.util.List;

public record BudgetProposal(
        String accommodationId,
        String transportId,
        List<String> attractionIds,
        String explanation
) {
    public BudgetProposal {
        attractionIds = DtoLists.immutableCopy(attractionIds);
    }
}