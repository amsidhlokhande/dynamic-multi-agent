package com.amsidh.mvc.config;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.InvalidMediaTypeException;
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
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Deque;
import java.util.Enumeration;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;

@Component
public class ApiSecurityFilter extends OncePerRequestFilter {

    public static final String API_KEY_HEADER = "X-API-Key";
    static final String WWW_AUTHENTICATE_VALUE = "ApiKey realm=\"dynamic-trip-planner\"";
    static final String API_CSP =
            "default-src 'none'; frame-ancestors 'none'; base-uri 'none'; form-action 'none'";
    static final String DOCS_CSP =
            "default-src 'self'; img-src 'self' data: https:; style-src 'self' 'unsafe-inline' https:; "
                    + "script-src 'self' 'unsafe-inline' https:; font-src 'self' data: https:; "
                    + "connect-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'self'";
    static final String HSTS_VALUE = "max-age=31536000; includeSubDomains";
    static final int DEFAULT_MAX_RATE_LIMIT_BUCKETS = ApiSecurityProperties.DEFAULT_MAX_RATE_LIMIT_BUCKETS;

    private static final Logger log = LoggerFactory.getLogger(ApiSecurityFilter.class);
    private static final long WINDOW_MS = 60_000L;
    private static final long SWEEP_INTERVAL_MS = 5_000L;
    private static final long CAP_RETRY_AFTER_SECONDS = 5L;
    private static final int RECOMMENDED_MIN_API_KEY_LENGTH = 32;
    private static final int MAX_IP_LENGTH = 45;
    private static final int MAX_XFF_ENTRIES = 16;

    private static final Set<String> BODY_METHODS = Set.of("POST", "PUT", "PATCH");
    private static final Set<String> DISALLOWED_METHODS = Set.of("TRACE", "TRACK");
    private static final Set<String> FORBIDDEN_KEY_QUERY_PARAMS = Set.of(
            "api_key", "apikey", "x-api-key", "x_api_key", "key", "token", "access_token"
    );
    private static final Set<String> FORBIDDEN_KEY_COOKIES = Set.of(
            "x-api-key", "x_api_key", "api_key", "apikey"
    );
    private static final Pattern IPV4_PATTERN = Pattern.compile(
            "^(?:25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)(?:\\.(?:25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)){3}$"
    );
    private static final Pattern IPV6_PATTERN = Pattern.compile(
            "^(?:[0-9a-fA-F]{1,4}:){7}[0-9a-fA-F]{1,4}$"
                    + "|^(?:[0-9a-fA-F]{1,4}:){1,7}:$"
                    + "|^(?:[0-9a-fA-F]{1,4}:){1,6}:[0-9a-fA-F]{1,4}$"
                    + "|^(?:[0-9a-fA-F]{1,4}:){1,5}(?::[0-9a-fA-F]{1,4}){1,2}$"
                    + "|^(?:[0-9a-fA-F]{1,4}:){1,4}(?::[0-9a-fA-F]{1,4}){1,3}$"
                    + "|^(?:[0-9a-fA-F]{1,4}:){1,3}(?::[0-9a-fA-F]{1,4}){1,4}$"
                    + "|^(?:[0-9a-fA-F]{1,4}:){1,2}(?::[0-9a-fA-F]{1,4}){1,5}$"
                    + "|^[0-9a-fA-F]{1,4}:(?:(?::[0-9a-fA-F]{1,4}){1,6})$"
                    + "|^:(?:(?::[0-9a-fA-F]{1,4}){1,7}|:)$"
                    + "|^::(?:[fF]{4}:)?(?:25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)(?:\\.(?:25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)){3}$"
    );

    private final ApiSecurityProperties properties;
    private final byte[] expectedKeyHash;
    private final Semaphore concurrencyLimiter;
    private final BoundedFixedWindowLimiter rateLimiter;
    private final BoundedFixedWindowLimiter authFailureLimiter;
    private final int authFailureLimitPerMinute;

    @Autowired
    public ApiSecurityFilter(ApiSecurityProperties properties) {
        this(properties, properties.maxRateLimitBuckets());
    }

    ApiSecurityFilter(ApiSecurityProperties properties, int maxRateLimitBuckets) {
        this.properties = properties;
        int cappedBuckets = Math.max(1, maxRateLimitBuckets);
        this.expectedKeyHash = properties.authEnabled()
                ? sha256(properties.apiKey().getBytes(StandardCharsets.UTF_8))
                : null;
        this.concurrencyLimiter = new Semaphore(properties.maxConcurrentRequests(), true);
        this.rateLimiter = new BoundedFixedWindowLimiter(cappedBuckets);
        this.authFailureLimiter = new BoundedFixedWindowLimiter(cappedBuckets);
        this.authFailureLimitPerMinute = Math.max(20, properties.rateLimitPerMinute() * 2);

        if (!properties.authEnabled()) {
            log.warn(
                    "API key authentication is DISABLED for /trips/**. Set TRIP_API_KEY "
                            + "(and TRIP_API_KEY_REQUIRED=true) before exposing this service beyond localhost."
            );
        } else if (properties.apiKey().length() < RECOMMENDED_MIN_API_KEY_LENGTH) {
            log.warn(
                    "Configured API key is shorter than {} characters. Use a high-entropy key of at least {} characters in production.",
                    RECOMMENDED_MIN_API_KEY_LENGTH,
                    RECOMMENDED_MIN_API_KEY_LENGTH
            );
        }
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain
    ) throws ServletException, IOException {
        String rawUri = request.getRequestURI();
        String appPath = resolveAppPath(request);
        String normalizedPath = normalizePath(appPath);

        applySecurityHeaders(request, response, normalizedPath);

        String method = request.getMethod() == null ? "" : request.getMethod().toUpperCase(Locale.ROOT);
        if (DISALLOWED_METHODS.contains(method)) {
            response.setHeader("Allow", "GET, POST, HEAD, OPTIONS");
            writeJsonError(
                    response,
                    HttpServletResponse.SC_METHOD_NOT_ALLOWED,
                    "Method Not Allowed",
                    "HTTP method is not permitted."
            );
            return;
        }

        if (containsUnsafePathSequence(rawUri) || containsUnsafePathSequence(appPath)) {
            writeJsonError(
                    response,
                    HttpServletResponse.SC_BAD_REQUEST,
                    "Bad Request",
                    "Invalid request path."
            );
            return;
        }

        if (!isProtectedApiPath(normalizedPath)) {
            filterChain.doFilter(request, response);
            return;
        }

        response.setHeader("Cache-Control", "no-store");
        response.setHeader("Pragma", "no-cache");
        response.setHeader("Expires", "0");

        String clientIp = resolveClientIp(request);

        if (hasApiKeyInQueryParam(request) || hasApiKeyInCookies(request)) {
            if (rejectAuthFailure(response, clientIp,
                    "API keys must be supplied in the " + API_KEY_HEADER + " header, not in query parameters or cookies.")) {
                return;
            }
            return;
        }

        String providedKey = extractSingleHeader(request, API_KEY_HEADER);
        if (properties.authEnabled()) {
            if (expectedKeyHash == null || !isValidApiKey(providedKey)) {
                rejectAuthFailure(response, clientIp, "Missing or invalid " + API_KEY_HEADER + " header.");
                return;
            }
        }

        String clientBucketKey = properties.authEnabled()
                ? "key:" + HexFormat.of().formatHex(sha256(providedKey.getBytes(StandardCharsets.UTF_8)))
                : "ip:" + clientIp;

        RateLimitResult rateLimit = rateLimiter.check(clientBucketKey, properties.rateLimitPerMinute());
        response.setHeader("X-RateLimit-Limit", String.valueOf(properties.rateLimitPerMinute()));
        response.setHeader("X-RateLimit-Remaining", String.valueOf(rateLimit.remaining()));
        if (rateLimit.retryAfterSeconds() > 0) {
            response.setHeader("Retry-After", String.valueOf(rateLimit.retryAfterSeconds()));
            writeJsonError(
                    response,
                    429,
                    "Too Many Requests",
                    "Rate limit exceeded. Retry later."
            );
            return;
        }

        long contentLength = request.getContentLengthLong();
        if (contentLength < -1L) {
            writeJsonError(
                    response,
                    HttpServletResponse.SC_BAD_REQUEST,
                    "Bad Request",
                    "Invalid Content-Length header."
            );
            return;
        }

        boolean isBodyMethod = BODY_METHODS.contains(method);
        if (isBodyMethod && contentLength > properties.maxRequestBodyBytes()) {
            writePayloadTooLarge(response);
            return;
        }

        if (isBodyMethod && !isJsonContentType(request.getContentType())) {
            writeJsonError(
                    response,
                    HttpServletResponse.SC_UNSUPPORTED_MEDIA_TYPE,
                    "Unsupported Media Type",
                    "Content-Type must be application/json."
            );
            return;
        }

        if (!concurrencyLimiter.tryAcquire()) {
            response.setHeader("Retry-After", String.valueOf(CAP_RETRY_AFTER_SECONDS));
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
            if (isBodyMethod) {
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

    private boolean rejectAuthFailure(HttpServletResponse response, String clientIp, String message) throws IOException {
        RateLimitResult authLimit = authFailureLimiter.check("authfail:" + clientIp, authFailureLimitPerMinute);
        if (authLimit.retryAfterSeconds() > 0) {
            response.setHeader("Retry-After", String.valueOf(authLimit.retryAfterSeconds()));
            writeJsonError(
                    response,
                    429,
                    "Too Many Requests",
                    "Too many authentication failures. Retry later."
            );
            return true;
        }
        response.setHeader("WWW-Authenticate", WWW_AUTHENTICATE_VALUE);
        writeJsonError(response, HttpServletResponse.SC_UNAUTHORIZED, "Unauthorized", message);
        return true;
    }

    private static String extractSingleHeader(HttpServletRequest request, String headerName) {
        Enumeration<String> values = request.getHeaders(headerName);
        if (values == null) {
            return null;
        }
        List<String> list = Collections.list(values);
        if (list.size() != 1) {
            return null;
        }
        return list.get(0);
    }

    private boolean isValidApiKey(String providedKey) {
        if (providedKey == null || providedKey.isBlank()) {
            return false;
        }
        if (providedKey.length() > ApiSecurityProperties.MAX_API_KEY_LENGTH) {
            return false;
        }
        if (containsControlChars(providedKey)) {
            return false;
        }
        byte[] providedHash = sha256(providedKey.getBytes(StandardCharsets.UTF_8));
        return MessageDigest.isEqual(expectedKeyHash, providedHash);
    }

    private static boolean hasApiKeyInQueryParam(HttpServletRequest request) {
        String queryString = request.getQueryString();
        if (queryString != null && !queryString.isEmpty()) {
            for (String pair : queryString.split("&")) {
                if (pair.isEmpty()) {
                    continue;
                }
                int eq = pair.indexOf('=');
                String name = eq >= 0 ? pair.substring(0, eq) : pair;
                if (FORBIDDEN_KEY_QUERY_PARAMS.contains(name.toLowerCase(Locale.ROOT))) {
                    return true;
                }
            }
        }
        Enumeration<String> paramNames = request.getParameterNames();
        if (paramNames != null) {
            while (paramNames.hasMoreElements()) {
                String name = paramNames.nextElement();
                if (name != null && FORBIDDEN_KEY_QUERY_PARAMS.contains(name.toLowerCase(Locale.ROOT))) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean hasApiKeyInCookies(HttpServletRequest request) {
        Cookie[] cookies = request.getCookies();
        if (cookies == null || cookies.length == 0) {
            return false;
        }
        for (Cookie cookie : cookies) {
            if (cookie != null && cookie.getName() != null
                    && FORBIDDEN_KEY_COOKIES.contains(cookie.getName().toLowerCase(Locale.ROOT))) {
                return true;
            }
        }
        return false;
    }

    String resolveClientIp(HttpServletRequest request) {
        String remoteAddr = sanitizeIpCandidate(request.getRemoteAddr());
        String safeRemote = remoteAddr != null ? remoteAddr : "unknown";

        if (!properties.trustForwardedFor() || !properties.isTrustedProxy(safeRemote)) {
            return safeRemote;
        }

        Enumeration<String> xffHeaders = request.getHeaders("X-Forwarded-For");
        if (xffHeaders == null) {
            return safeRemote;
        }

        List<String> headerValues = Collections.list(xffHeaders);
        if (headerValues.isEmpty()) {
            return safeRemote;
        }

        StringBuilder combined = new StringBuilder();
        for (String value : headerValues) {
            if (value == null || value.isBlank() || containsControlChars(value)) {
                continue;
            }
            if (!combined.isEmpty()) {
                combined.append(',');
            }
            combined.append(value);
        }
        if (combined.isEmpty()) {
            return safeRemote;
        }

        String[] parts = combined.toString().split(",");
        int inspected = 0;
        for (int i = parts.length - 1; i >= 0 && inspected < MAX_XFF_ENTRIES; i--) {
            inspected++;
            String candidate = sanitizeIpCandidate(parts[i]);
            if (candidate == null) {
                return safeRemote;
            }
            if (!properties.isTrustedProxy(candidate)) {
                return candidate;
            }
        }
        return safeRemote;
    }

    private static String sanitizeIpCandidate(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty() || trimmed.length() > MAX_IP_LENGTH || containsControlChars(trimmed)) {
            return null;
        }
        if (IPV4_PATTERN.matcher(trimmed).matches() || IPV6_PATTERN.matcher(trimmed).matches()) {
            return trimmed;
        }
        return null;
    }

    private static boolean isJsonContentType(String contentTypeHeader) {
        if (contentTypeHeader == null || contentTypeHeader.isBlank() || containsControlChars(contentTypeHeader)) {
            return false;
        }
        try {
            MediaType mediaType = MediaType.parseMediaType(contentTypeHeader);
            if (MediaType.APPLICATION_JSON.isCompatibleWith(mediaType)) {
                return true;
            }
            String subtype = mediaType.getSubtype();
            return "application".equalsIgnoreCase(mediaType.getType())
                    && subtype != null
                    && subtype.toLowerCase(Locale.ROOT).endsWith("+json");
        } catch (InvalidMediaTypeException ex) {
            return false;
        }
    }

    private static String resolveAppPath(HttpServletRequest request) {
        String servletPath = request.getServletPath();
        String pathInfo = request.getPathInfo();
        if (servletPath != null && !servletPath.isEmpty()) {
            return pathInfo == null || pathInfo.isEmpty() ? servletPath : servletPath + pathInfo;
        }
        String uri = request.getRequestURI();
        String ctx = request.getContextPath();
        if (uri != null && ctx != null && !ctx.isEmpty() && uri.startsWith(ctx)) {
            return uri.substring(ctx.length());
        }
        return uri == null ? "" : uri;
    }

    private static boolean containsUnsafePathSequence(String path) {
        if (path == null || path.isEmpty()) {
            return false;
        }
        String lower = path.toLowerCase(Locale.ROOT);
        return path.indexOf('\0') >= 0
                || path.indexOf('\\') >= 0
                || lower.contains("%00")
                || lower.contains("%2f")
                || lower.contains("%5c");
    }

    private static String normalizePath(String rawPath) {
        if (rawPath == null || rawPath.isEmpty()) {
            return "/";
        }
        String[] segments = rawPath.split("/");
        Deque<String> resolved = new ArrayDeque<>();
        for (String segment : segments) {
            int semi = segment.indexOf(';');
            String clean = semi >= 0 ? segment.substring(0, semi) : segment;
            if (clean.isEmpty() || ".".equals(clean)) {
                continue;
            }
            if ("..".equals(clean)) {
                if (!resolved.isEmpty()) {
                    resolved.removeLast();
                }
                continue;
            }
            resolved.addLast(clean);
        }
        if (resolved.isEmpty()) {
            return "/";
        }
        StringBuilder sb = new StringBuilder();
        for (String part : resolved) {
            sb.append('/').append(part);
        }
        return sb.toString();
    }

    private static boolean isProtectedApiPath(String normalizedPath) {
        if (normalizedPath == null) {
            return false;
        }
        String lower = normalizedPath.toLowerCase(Locale.ROOT);
        return lower.equals("/trips") || lower.startsWith("/trips/");
    }

    private static boolean isDocsUiPath(String normalizedPath) {
        if (normalizedPath == null) {
            return false;
        }
        String lower = normalizedPath.toLowerCase(Locale.ROOT);
        return lower.equals("/scalar") || lower.startsWith("/scalar/");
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

    private void applySecurityHeaders(HttpServletRequest request, HttpServletResponse response, String normalizedPath) {
        response.setHeader("X-Content-Type-Options", "nosniff");
        response.setHeader("X-Frame-Options", "DENY");
        response.setHeader("Referrer-Policy", "no-referrer");
        response.setHeader("Permissions-Policy", "geolocation=(), microphone=(), camera=(), payment=(), usb=()");
        response.setHeader("Cross-Origin-Resource-Policy", "same-origin");
        response.setHeader("Cross-Origin-Opener-Policy", "same-origin");
        response.setHeader(
                "Content-Security-Policy",
                isDocsUiPath(normalizedPath) ? DOCS_CSP : API_CSP
        );
        if (properties.hstsEnabled() || request.isSecure()) {
            response.setHeader("Strict-Transport-Security", HSTS_VALUE);
        }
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
                "{\"error\":\"" + escapeJson(error) + "\",\"message\":\"" + escapeJson(message) + "\"}"
        );
    }

    private static String escapeJson(String value) {
        if (value == null || value.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        return sb.toString();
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

    private static byte[] sha256(byte[] value) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(value);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 algorithm unavailable.", ex);
        }
    }

    private record WindowBucket(long windowStartMs, AtomicInteger count) {
    }

    private record RateLimitResult(long retryAfterSeconds, int remaining) {
    }

    static final class BoundedFixedWindowLimiter {
        private final int maxBuckets;
        private final ConcurrentHashMap<String, WindowBucket> buckets = new ConcurrentHashMap<>();
        private final AtomicLong lastSweepMs = new AtomicLong(0L);

        BoundedFixedWindowLimiter(int maxBuckets) {
            this.maxBuckets = Math.max(1, maxBuckets);
        }

        RateLimitResult check(String clientKey, int limitPerMinute) {
            long now = System.currentTimeMillis();
            int size = buckets.size();
            if (size >= maxBuckets / 2 && (size >= maxBuckets || now - lastSweepMs.get() >= SWEEP_INTERVAL_MS)) {
                sweepExpired(now);
            }
            if (buckets.size() >= maxBuckets && !buckets.containsKey(clientKey)) {
                sweepExpired(now);
                if (buckets.size() >= maxBuckets) {
                    return new RateLimitResult(CAP_RETRY_AFTER_SECONDS, 0);
                }
            }

            WindowBucket bucket = buckets.compute(clientKey, (k, existing) -> {
                if (existing == null || now - existing.windowStartMs >= WINDOW_MS) {
                    return new WindowBucket(now, new AtomicInteger(1));
                }
                existing.count.incrementAndGet();
                return existing;
            });

            int count = bucket.count.get();
            if (count > limitPerMinute) {
                long remainingMs = Math.max(1_000L, WINDOW_MS - (now - bucket.windowStartMs));
                long retryAfter = Math.min(WINDOW_MS / 1_000L, (remainingMs + 999L) / 1_000L);
                return new RateLimitResult(retryAfter, 0);
            }
            return new RateLimitResult(0L, Math.max(0, limitPerMinute - count));
        }

        int size() {
            return buckets.size();
        }

        private void sweepExpired(long now) {
            long last = lastSweepMs.get();
            if (now - last >= SWEEP_INTERVAL_MS && lastSweepMs.compareAndSet(last, now)) {
                buckets.entrySet().removeIf(entry -> now - entry.getValue().windowStartMs >= WINDOW_MS);
            }
        }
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

                @Override
                public int read(byte[] b, int off, int len) {
                    return bais.read(b, off, len);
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
