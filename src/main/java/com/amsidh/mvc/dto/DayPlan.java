package com.amsidh.mvc.dto;

import java.util.List;

public record DayPlan(
        int day,
        List<String> attractionIds,
        String morning,
        String afternoon,
        String evening
) {
    public DayPlan {
        attractionIds = DtoLists.immutableCopy(attractionIds);
    }
}