package com.amsidh.mvc.dto;


import java.util.List;

public record TripResponse(
        WorkflowStatus status,
        String message,
        TripState state,
        List<WorkflowStep> executionTrace
) {
    public TripResponse {
        executionTrace = DtoLists.immutableCopy(executionTrace);
    }
}