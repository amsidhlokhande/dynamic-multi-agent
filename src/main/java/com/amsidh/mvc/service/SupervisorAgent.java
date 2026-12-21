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

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;

@Component
public class SupervisorAgent {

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
        return client.prompt()
                .user(userSpec -> userSpec
                        .text(agentProperties.supervisor().userPrompt(), StandardCharsets.UTF_8)
                        .param("partySummary", TripChecks.partySummary(state.request()))
                        .param("state", TripChecks.compactState(state))
                        .param("itineraryIssues", String.valueOf(TripChecks.itineraryIssues(state)))
                        .param("history", TripChecks.compactHistory(history))
                        .param("allowedActions", String.valueOf(allowedActions))
                        .param("remainingSteps", String.valueOf(remainingSteps)))
                .call()
                .entity(SupervisorDecision.class);
    }
}