package com.amsidh.mvc.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "trip.security")
public record ApiSecurityProperties(
        String apiKey,
        boolean requireApiKey,
        Integer maxConcurrentRequests,
        Integer rateLimitPerMinute,
        Long maxRequestBodyBytes
) {
    public static final int DEFAULT_MAX_CONCURRENT_REQUESTS = 5;
    public static final int DEFAULT_RATE_LIMIT_PER_MINUTE = 10;
    public static final long DEFAULT_MAX_REQUEST_BODY_BYTES = 65_536L;

    public ApiSecurityProperties {
        int concurrent = maxConcurrentRequests == null ? DEFAULT_MAX_CONCURRENT_REQUESTS : maxConcurrentRequests;
        int rateLimit = rateLimitPerMinute == null ? DEFAULT_RATE_LIMIT_PER_MINUTE : rateLimitPerMinute;
        long maxBytes = maxRequestBodyBytes == null ? DEFAULT_MAX_REQUEST_BODY_BYTES : maxRequestBodyBytes;

        if (concurrent < 1) {
            throw new IllegalArgumentException("trip.security.max-concurrent-requests must be at least 1.");
        }
        if (rateLimit < 1) {
            throw new IllegalArgumentException("trip.security.rate-limit-per-minute must be at least 1.");
        }
        if (maxBytes < 1024L) {
            throw new IllegalArgumentException("trip.security.max-request-body-bytes must be at least 1024.");
        }
        if (requireApiKey && (apiKey == null || apiKey.isBlank())) {
            throw new IllegalArgumentException(
                    "trip.security.api-key must be configured when trip.security.require-api-key=true."
            );
        }

        maxConcurrentRequests = concurrent;
        rateLimitPerMinute = rateLimit;
        maxRequestBodyBytes = maxBytes;
    }

    public boolean authEnabled() {
        return requireApiKey || (apiKey != null && !apiKey.isBlank());
    }
}
