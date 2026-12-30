package com.amsidh.mvc.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

import java.util.LinkedHashSet;
import java.util.Set;

@ConfigurationProperties(prefix = "trip.security")
public record ApiSecurityProperties(
        String apiKey,
        Boolean requireApiKey,
        Integer maxConcurrentRequests,
        Integer rateLimitPerMinute,
        Long maxRequestBodyBytes,
        Boolean trustForwardedFor,
        Set<String> trustedProxies,
        Boolean hstsEnabled,
        Integer maxRateLimitBuckets
) {
    public static final int DEFAULT_MAX_CONCURRENT_REQUESTS = 5;
    public static final int DEFAULT_RATE_LIMIT_PER_MINUTE = 10;
    public static final long DEFAULT_MAX_REQUEST_BODY_BYTES = 65_536L;
    public static final int DEFAULT_MAX_RATE_LIMIT_BUCKETS = 10_000;
    public static final int MAX_API_KEY_LENGTH = 256;
    public static final int MAX_ALLOWED_RATE_LIMIT_BUCKETS = 1_000_000;

    public ApiSecurityProperties(
            String apiKey,
            boolean requireApiKey,
            Integer maxConcurrentRequests,
            Integer rateLimitPerMinute,
            Long maxRequestBodyBytes
    ) {
        this(
                apiKey,
                requireApiKey,
                maxConcurrentRequests,
                rateLimitPerMinute,
                maxRequestBodyBytes,
                false,
                Set.of(),
                false,
                DEFAULT_MAX_RATE_LIMIT_BUCKETS
        );
    }

    @ConstructorBinding
    public ApiSecurityProperties {
        boolean enforceApiKey = requireApiKey == null || requireApiKey;
        int concurrent = maxConcurrentRequests == null ? DEFAULT_MAX_CONCURRENT_REQUESTS : maxConcurrentRequests;
        int rateLimit = rateLimitPerMinute == null ? DEFAULT_RATE_LIMIT_PER_MINUTE : rateLimitPerMinute;
        long maxBytes = maxRequestBodyBytes == null ? DEFAULT_MAX_REQUEST_BODY_BYTES : maxRequestBodyBytes;
        boolean trustXff = Boolean.TRUE.equals(trustForwardedFor);
        boolean hsts = Boolean.TRUE.equals(hstsEnabled);
        int maxBuckets = maxRateLimitBuckets == null ? DEFAULT_MAX_RATE_LIMIT_BUCKETS : maxRateLimitBuckets;

        Set<String> normalizedProxies = normalizeTrustedProxies(trustedProxies);

        if (concurrent < 1) {
            throw new IllegalArgumentException("trip.security.max-concurrent-requests must be at least 1.");
        }
        if (rateLimit < 1) {
            throw new IllegalArgumentException("trip.security.rate-limit-per-minute must be at least 1.");
        }
        if (maxBytes < 1024L) {
            throw new IllegalArgumentException("trip.security.max-request-body-bytes must be at least 1024.");
        }
        if (maxBuckets < 1 || maxBuckets > MAX_ALLOWED_RATE_LIMIT_BUCKETS) {
            throw new IllegalArgumentException(
                    "trip.security.max-rate-limit-buckets must be between 1 and "
                            + MAX_ALLOWED_RATE_LIMIT_BUCKETS + "."
            );
        }
        if (apiKey != null && !apiKey.isEmpty()) {
            if (apiKey.isBlank()) {
                throw new IllegalArgumentException("trip.security.api-key must not be whitespace-only.");
            }
            if (apiKey.length() > MAX_API_KEY_LENGTH) {
                throw new IllegalArgumentException(
                        "trip.security.api-key must not exceed " + MAX_API_KEY_LENGTH + " characters."
                );
            }
            if (containsControlChars(apiKey)) {
                throw new IllegalArgumentException("trip.security.api-key must not contain control characters.");
            }
        }
        if (enforceApiKey && (apiKey == null || apiKey.isBlank())) {
            throw new IllegalArgumentException(
                    "trip.security.api-key must be configured when trip.security.require-api-key=true."
            );
        }
        if (trustXff && normalizedProxies.isEmpty()) {
            throw new IllegalArgumentException(
                    "trip.security.trusted-proxies must be configured when trip.security.trust-forwarded-for=true."
            );
        }

        requireApiKey = enforceApiKey;
        maxConcurrentRequests = concurrent;
        rateLimitPerMinute = rateLimit;
        maxRequestBodyBytes = maxBytes;
        trustForwardedFor = trustXff;
        trustedProxies = normalizedProxies;
        hstsEnabled = hsts;
        maxRateLimitBuckets = maxBuckets;
    }

    public boolean authEnabled() {
        return Boolean.TRUE.equals(requireApiKey) || (apiKey != null && !apiKey.isBlank());
    }

    public boolean isTrustedProxy(String remoteAddr) {
        if (remoteAddr == null || remoteAddr.isBlank()) {
            return false;
        }
        return trustedProxies.contains(remoteAddr.trim());
    }

    @Override
    public String toString() {
        return "ApiSecurityProperties["
                + "apiKey=" + (apiKey == null || apiKey.isEmpty() ? "<unset>" : "<redacted>")
                + ", requireApiKey=" + requireApiKey
                + ", maxConcurrentRequests=" + maxConcurrentRequests
                + ", rateLimitPerMinute=" + rateLimitPerMinute
                + ", maxRequestBodyBytes=" + maxRequestBodyBytes
                + ", trustForwardedFor=" + trustForwardedFor
                + ", trustedProxies=" + trustedProxies
                + ", hstsEnabled=" + hstsEnabled
                + ", maxRateLimitBuckets=" + maxRateLimitBuckets
                + "]";
    }

    private static Set<String> normalizeTrustedProxies(Set<String> raw) {
        if (raw == null || raw.isEmpty()) {
            return Set.of();
        }
        Set<String> normalized = new LinkedHashSet<>();
        for (String entry : raw) {
            if (entry == null) {
                continue;
            }
            String trimmed = entry.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            if (containsControlChars(trimmed) || trimmed.indexOf(' ') >= 0) {
                throw new IllegalArgumentException(
                        "trip.security.trusted-proxies entries must not contain whitespace or control characters."
                );
            }
            normalized.add(trimmed);
        }
        return Set.copyOf(normalized);
    }

    private static boolean containsControlChars(String value) {
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c <= 0x1F || c == 0x7F) {
                return true;
            }
        }
        return false;
    }
}
