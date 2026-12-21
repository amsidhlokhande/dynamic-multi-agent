package com.amsidh.mvc.config;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

@Component
public class ApiSecurityFilter extends OncePerRequestFilter {

    public static final String API_KEY_HEADER = "X-API-Key";
    private static final Logger log = LoggerFactory.getLogger(ApiSecurityFilter.class);
    private static final long WINDOW_MS = 60_000L;
    private static final long SWEEP_INTERVAL_MS = 5_000L;
    static final int DEFAULT_MAX_RATE_LIMIT_BUCKETS = 10_000;
    private static final Set<String> BODY_METHODS = Set.of("POST", "PUT", "PATCH");

    private final ApiSecurityProperties properties;
    private final byte[] expectedKeyHash;
    private final Semaphore concurrencyLimiter;
    private final int maxRateLimitBuckets;
    private final ConcurrentHashMap<String, WindowBucket> rateLimitBuckets = new ConcurrentHashMap<>();
    private final AtomicLong lastSweepMs = new AtomicLong(0L);

    @org.springframework.beans.factory.annotation.Autowired
    public ApiSecurityFilter(ApiSecurityProperties properties) {
        this(properties, DEFAULT_MAX_RATE_LIMIT_BUCKETS);
    }

    ApiSecurityFilter(ApiSecurityProperties properties, int maxRateLimitBuckets) {
        this.properties = properties;
        this.maxRateLimitBuckets = Math.max(1, maxRateLimitBuckets);
        this.expectedKeyHash = properties.authEnabled()
                ? sha256(properties.apiKey().getBytes(StandardCharsets.UTF_8))
                : null;
        this.concurrencyLimiter = new Semaphore(properties.maxConcurrentRequests(), true);

        if (!properties.authEnabled()) {
            log.warn(
                    "API key authentication is DISABLED for /trips/**. Set TRIP_API_KEY "
                            + "(and TRIP_API_KEY_REQUIRED=true) before exposing this service beyond localhost."
            );
        }
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain
    ) throws ServletException, IOException {
        applySecurityHeaders(response);

        String path = resolveAppPath(request);
        if (!isProtectedApiPath(path)) {
            filterChain.doFilter(request, response);
            return;
        }

        response.setHeader("Cache-Control", "no-store");
        response.setHeader("Pragma", "no-cache");

        String providedKey = request.getHeader(API_KEY_HEADER);
        if (properties.authEnabled() && !isValidApiKey(providedKey)) {
            writeJsonError(
                    response,
                    HttpServletResponse.SC_UNAUTHORIZED,
                    "Unauthorized",
                    "Missing or invalid " + API_KEY_HEADER + " header."
            );
            return;
        }

        String clientBucketKey = properties.authEnabled()
                ? "key:" + HexFormat.of().formatHex(sha256(providedKey.getBytes(StandardCharsets.UTF_8)))
                : "ip:" + String.valueOf(request.getRemoteAddr());

        long retryAfterSeconds = checkRateLimit(clientBucketKey);
        if (retryAfterSeconds > 0) {
            response.setHeader("Retry-After", String.valueOf(retryAfterSeconds));
            writeJsonError(
                    response,
                    429,
                    "Too Many Requests",
                    "Rate limit exceeded. Retry later."
            );
            return;
        }

        if (BODY_METHODS.contains(request.getMethod())
                && request.getContentLengthLong() > properties.maxRequestBodyBytes()) {
            writePayloadTooLarge(response);
            return;
        }

        if (!concurrencyLimiter.tryAcquire()) {
            response.setHeader("Retry-After", "5");
            writeJsonError(
                    response,
                    429,
                    "Too Many Requests",
                    "Too many concurrent trip planning requests. Retry shortly."
            );
            return;
        }

        try {
            HttpServletRequest requestToUse = request;
            if (BODY_METHODS.contains(request.getMethod())) {
                byte[] body = readBoundedBody(request.getInputStream(), properties.maxRequestBodyBytes());
                if (body == null) {
                    writePayloadTooLarge(response);
                    return;
                }
                requestToUse = new CachedBodyRequestWrapper(request, body);
            }
            filterChain.doFilter(requestToUse, response);
        } finally {
            concurrencyLimiter.release();
        }
    }

    private static String resolveAppPath(HttpServletRequest request) {
        String servletPath = request.getServletPath();
        if (servletPath != null && !servletPath.isEmpty()) {
            return servletPath;
        }
        String uri = request.getRequestURI();
        String ctx = request.getContextPath();
        if (uri != null && ctx != null && uri.startsWith(ctx)) {
            return uri.substring(ctx.length());
        }
        return uri == null ? "" : uri;
    }

    private static boolean isProtectedApiPath(String servletPath) {
        return servletPath != null && (servletPath.equals("/trips") || servletPath.startsWith("/trips/"));
    }

    private boolean isValidApiKey(String providedKey) {
        if (providedKey == null || providedKey.isBlank()) {
            return false;
        }
        byte[] providedHash = sha256(providedKey.getBytes(StandardCharsets.UTF_8));
        return MessageDigest.isEqual(expectedKeyHash, providedHash);
    }

    private long checkRateLimit(String clientKey) {
        long now = System.currentTimeMillis();
        if (rateLimitBuckets.size() >= maxRateLimitBuckets && !rateLimitBuckets.containsKey(clientKey)) {
            long last = lastSweepMs.get();
            if (now - last >= SWEEP_INTERVAL_MS && lastSweepMs.compareAndSet(last, now)) {
                rateLimitBuckets.entrySet().removeIf(entry -> now - entry.getValue().windowStartMs >= WINDOW_MS);
            }
            if (rateLimitBuckets.size() >= maxRateLimitBuckets) {
                return 5L;
            }
        }

        WindowBucket bucket = rateLimitBuckets.compute(clientKey, (k, existing) -> {
            if (existing == null || now - existing.windowStartMs >= WINDOW_MS) {
                return new WindowBucket(now, new AtomicInteger(1));
            }
            existing.count.incrementAndGet();
            return existing;
        });

        if (bucket.count.get() > properties.rateLimitPerMinute()) {
            long remainingMs = Math.max(1_000L, WINDOW_MS - (now - bucket.windowStartMs));
            return (remainingMs + 999L) / 1_000L;
        }
        return 0L;
    }

    private static byte[] readBoundedBody(InputStream inputStream, long maxBytes) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        byte[] chunk = new byte[4096];
        long total = 0L;
        int read;
        while ((read = inputStream.read(chunk)) != -1) {
            total += read;
            if (total > maxBytes) {
                return null;
            }
            buffer.write(chunk, 0, read);
        }
        return buffer.toByteArray();
    }

    private static void applySecurityHeaders(HttpServletResponse response) {
        response.setHeader("X-Content-Type-Options", "nosniff");
        response.setHeader("X-Frame-Options", "DENY");
        response.setHeader("Referrer-Policy", "no-referrer");
    }

    private void writePayloadTooLarge(HttpServletResponse response) throws IOException {
        writeJsonError(
                response,
                HttpServletResponse.SC_REQUEST_ENTITY_TOO_LARGE,
                "Payload Too Large",
                "Request body exceeds maximum allowed size of " + properties.maxRequestBodyBytes() + " bytes."
        );
    }

    private static void writeJsonError(
            HttpServletResponse response,
            int status,
            String error,
            String message
    ) throws IOException {
        response.setStatus(status);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.getWriter().write(
                "{\"error\":\"" + error + "\",\"message\":\"" + message + "\"}"
        );
    }

    private static byte[] sha256(byte[] value) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(value);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 algorithm unavailable.", ex);
        }
    }

    private record WindowBucket(long windowStartMs, AtomicInteger count) {
    }

    private static final class CachedBodyRequestWrapper extends HttpServletRequestWrapper {
        private final byte[] body;

        private CachedBodyRequestWrapper(HttpServletRequest request, byte[] body) {
            super(request);
            this.body = body;
        }

        @Override
        public ServletInputStream getInputStream() {
            ByteArrayInputStream bais = new ByteArrayInputStream(body);
            return new ServletInputStream() {
                @Override
                public boolean isFinished() {
                    return bais.available() == 0;
                }

                @Override
                public boolean isReady() {
                    return true;
                }

                @Override
                public void setReadListener(ReadListener readListener) {
                    throw new UnsupportedOperationException("Async read not supported.");
                }

                @Override
                public int read() {
                    return bais.read();
                }
            };
        }

        @Override
        public BufferedReader getReader() {
            return new BufferedReader(new InputStreamReader(getInputStream(), StandardCharsets.UTF_8));
        }

        @Override
        public int getContentLength() {
            return body.length;
        }

        @Override
        public long getContentLengthLong() {
            return body.length;
        }
    }
}
