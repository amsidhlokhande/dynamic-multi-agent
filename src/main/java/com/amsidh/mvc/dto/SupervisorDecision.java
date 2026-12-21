package com.amsidh.mvc.dto;

public record SupervisorDecision(
        NextAction action,
        String reason,
        String instructions
) {
}