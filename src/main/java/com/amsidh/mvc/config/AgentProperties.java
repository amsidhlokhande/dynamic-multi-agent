package com.amsidh.mvc.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.Resource;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

@ConfigurationProperties(prefix = "trip.agents")
public record AgentProperties(
        AgentSpec research,
        AgentSpec budget,
        AgentSpec itinerary,
        AgentSpec review,
        AgentSpec supervisor
) {
    private static final int MAX_PROMPT_CACHE_SIZE = 64;
    private static final Map<String, String> PROMPT_CONTENT_CACHE =
            Collections.synchronizedMap(new LinkedHashMap<>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, String> eldest) {
                    return size() > MAX_PROMPT_CACHE_SIZE;
                }
            });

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

        /**
         * Returns the cached UTF-8 content of {@link #systemPrompt()}, avoiding classpath I/O on every call.
         */
        public String systemPromptText() {
            return loadCachedPrompt(systemPrompt, "system-prompt");
        }

        /**
         * Returns the cached UTF-8 content of {@link #userPrompt()}, avoiding classpath I/O on every call.
         */
        public String userPromptText() {
            return loadCachedPrompt(userPrompt, "user-prompt");
        }
    }

    private static void validatePrompt(Resource prompt, String propertyName) {
        if (prompt == null) {
            throw new IllegalArgumentException(propertyName + " resource must not be null");
        }
        if (!(prompt instanceof ClassPathResource classPathResource)) {
            throw new IllegalArgumentException(
                    propertyName + " must use a classpath: resource (got " + prompt.getClass().getSimpleName() + ")."
            );
        }
        String path = classPathResource.getPath();
        if (path.contains("..") || path.contains("\\") || path.indexOf('\0') >= 0) {
            throw new IllegalArgumentException(
                    propertyName + " classpath path must not contain traversal segments or null bytes."
            );
        }
        if (!path.startsWith("prompts/")) {
            throw new IllegalArgumentException(
                    propertyName + " must reside under classpath:prompts/ (got " + path + ")."
            );
        }
        if (!prompt.exists()) {
            throw new IllegalArgumentException(propertyName + " resource must exist: " + path);
        }
        String content = PROMPT_CONTENT_CACHE.get(path);
        if (content == null) {
            content = readPrompt(prompt, path, propertyName);
            if (content.isBlank()) {
                throw new IllegalArgumentException(propertyName + " resource must not be blank: " + path);
            }
            PROMPT_CONTENT_CACHE.put(path, content);
        }
    }

    private static String loadCachedPrompt(Resource prompt, String propertyName) {
        String path = ((ClassPathResource) prompt).getPath();
        String cached = PROMPT_CONTENT_CACHE.get(path);
        if (cached != null) {
            return cached;
        }
        String loaded = readPrompt(prompt, path, propertyName);
        if (loaded.isBlank()) {
            throw new IllegalArgumentException(propertyName + " resource must not be blank: " + path);
        }
        PROMPT_CONTENT_CACHE.put(path, loaded);
        return loaded;
    }

    private static String readPrompt(Resource prompt, String path, String propertyName) {
        try {
            return prompt.getContentAsString(StandardCharsets.UTF_8);
        } catch (IOException ex) {
            throw new UncheckedIOException("Failed to read " + propertyName + " resource: " + path, ex);
        }
    }

    private static void requirePresent(AgentSpec spec, String name) {
        if (spec == null) {
            throw new IllegalArgumentException("Missing configuration for trip.agents." + name);
        }
    }

    static int promptCacheSize() {
        return PROMPT_CONTENT_CACHE.size();
    }

    static void clearPromptCache() {
        PROMPT_CONTENT_CACHE.clear();
    }
}