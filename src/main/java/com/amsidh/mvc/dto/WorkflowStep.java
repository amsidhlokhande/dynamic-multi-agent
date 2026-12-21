package com.amsidh.mvc.dto;

public record WorkflowStep(
        int step,
        NextAction action,
        String reason,
        String instructions
) {
}