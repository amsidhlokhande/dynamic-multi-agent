package com.amsidh.mvc.service;

import com.amsidh.mvc.config.AgentProperties;
import com.amsidh.mvc.dto.NextAction;
import com.amsidh.mvc.dto.SupervisorDecision;
import com.amsidh.mvc.dto.TripState;
import com.amsidh.mvc.dto.WorkflowStep;
import com.amsidh.mvc.util.TripChecks;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

import java.util.EnumSet;
import java.util.List;
import java.util.Set;

@Component
public class SupervisorAgent {

    static final int MAX_STATE_PROMPT_CHARS = 12_000;
    static final int MAX_HISTORY_PROMPT_CHARS = 2_000;
    private static final String TRUNCATION_MARKER = "\n...[truncated]...\n";

    private final ChatClient client;
    private final AgentProperties agentProperties;

    public SupervisorAgent(
            @Qualifier("supervisorClient") ChatClient client,
            AgentProperties agentProperties
    ) {
        this.client = client;
        this.agentProperties = agentProperties;
    }

    public SupervisorDecision decide(
            TripState state,
            List<WorkflowStep> history,
            Set<NextAction> allowedActions,
            int remainingSteps
    ) {
        return decide(state, history, allowedActions, remainingSteps, TripChecks.itineraryIssues(state));
    }

    public SupervisorDecision decide(
            TripState state,
            List<WorkflowStep> history,
            Set<NextAction> allowedActions,
            int remainingSteps,
            List<String> itineraryIssues
    ) {
        String promptTemplate = agentProperties.supervisor().userPromptText();
        String compactState = capStateForPrompt(TripChecks.compactState(state), MAX_STATE_PROMPT_CHARS);
        String compactHistory = capTailForPrompt(TripChecks.compactHistory(history), MAX_HISTORY_PROMPT_CHARS);
        String orderedAllowed = allowedActions == null || allowedActions.isEmpty()
                ? "[]"
                : String.valueOf(EnumSet.copyOf(allowedActions));

        return client.prompt()
                .user(userSpec -> userSpec
                        .text(promptTemplate)
                        .param("partySummary", TripChecks.partySummary(state.request()))
                        .param("state", compactState)
                        .param("itineraryIssues", String.valueOf(itineraryIssues))
                        .param("history", compactHistory)
                        .param("allowedActions", orderedAllowed)
                        .param("remainingSteps", String.valueOf(remainingSteps)))
                .call()
                .entity(SupervisorDecision.class);
    }

    static String capStateForPrompt(String value, int maxChars) {
        if (value == null || value.length() <= maxChars) {
            return value == null ? "" : value;
        }
        int budget = maxChars - TRUNCATION_MARKER.length();
        if (budget <= 0) {
            return value.substring(0, Math.max(0, maxChars));
        }
        // Keep slightly more of the tail so recent budget/itinerary/review signals stay intact.
        int headChars = budget / 3;
        int tailChars = budget - headChars;
        return value.substring(0, headChars)
                + TRUNCATION_MARKER
                + value.substring(value.length() - tailChars);
    }

    static String capTailForPrompt(String value, int maxChars) {
        if (value == null || value.length() <= maxChars) {
            return value == null ? "" : value;
        }
        int keep = maxChars - TRUNCATION_MARKER.length();
        if (keep <= 0) {
            return value.substring(value.length() - Math.max(0, maxChars));
        }
        return TRUNCATION_MARKER + value.substring(value.length() - keep);
    }
}