package com.amsidh.mvc.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.core.io.Resource;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;

@ConfigurationProperties(prefix = "trip.agents")
public record AgentProperties(
        AgentSpec research,
        AgentSpec budget,
        AgentSpec itinerary,
        AgentSpec review,
        AgentSpec supervisor
) {
    public AgentProperties {
        requirePresent(research, "research");
        requirePresent(budget, "budget");
        requirePresent(itinerary, "itinerary");
        requirePresent(review, "review");
        requirePresent(supervisor, "supervisor");
    }

    public record AgentSpec(Resource systemPrompt, Resource userPrompt) {
        public AgentSpec {
            validatePrompt(systemPrompt, "system-prompt");
            validatePrompt(userPrompt, "user-prompt");
        }
    }

    private static void validatePrompt(Resource prompt, String propertyName) {
        if (prompt == null) {
            throw new IllegalArgumentException(propertyName + " resource must not be null");
        }
        if (!prompt.exists()) {
            throw new IllegalArgumentException(propertyName + " resource must exist: " + prompt.getDescription());
        }
        try {
            if (prompt.getContentAsString(StandardCharsets.UTF_8).isBlank()) {
                throw new IllegalArgumentException(propertyName + " resource must not be blank: " + prompt.getDescription());
            }
        } catch (IOException ex) {
            throw new UncheckedIOException("Failed to read " + propertyName + " resource: " + prompt.getDescription(), ex);
        }
    }

    private static void requirePresent(AgentSpec spec, String name) {
        if (spec == null) {
            throw new IllegalArgumentException("Missing configuration for trip.agents." + name);
        }
    }
}