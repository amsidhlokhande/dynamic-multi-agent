package com.amsidh.mvc.config;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ApiSecurityFilterTest {

    private static MockHttpServletRequest jsonPost(String path) {
        MockHttpServletRequest req = new MockHttpServletRequest("POST", path);
        req.setServletPath(path);
        req.setContentType(MediaType.APPLICATION_JSON_VALUE);
        req.setContent("{}".getBytes(StandardCharsets.UTF_8));
        return req;
    }

    @Test
    void properties_failClosedAndValidateInputsAndRedactToString() {
        assertThatThrownBy(() -> new ApiSecurityProperties("", true, 5, 10, 65536L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("trip.security.api-key");

        // Null requireApiKey must fail closed (default to true)
        assertThatThrownBy(() -> new ApiSecurityProperties("", null, 5, 10, 65536L, false, Set.of(), false, 100))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("trip.security.api-key");

        // Whitespace-only key rejected even when requireApiKey=false
        assertThatThrownBy(() -> new ApiSecurityProperties("   ", false, 5, 10, 65536L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("whitespace-only");

        // Control chars in API key rejected
        assertThatThrownBy(() -> new ApiSecurityProperties("abc\r\ndef", true, 5, 10, 65536L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("control characters");

        // Oversized API key rejected
        assertThatThrownBy(() -> new ApiSecurityProperties("k".repeat(257), true, 5, 10, 65536L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("must not exceed");

        // trustForwardedFor=true without trustedProxies rejected
        assertThatThrownBy(() -> new ApiSecurityProperties("secret-123", true, 5, 10, 65536L, true, Set.of(), false, 100))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("trusted-proxies");

        // toString must never leak the configured secret
        ApiSecurityProperties props = new ApiSecurityProperties("super-secret-value-xyz", true, 5, 10, 65536L);
        assertThat(props.toString())
                .doesNotContain("super-secret-value-xyz")
                .contains("<redacted>");
    }

    @Test
    void filter_enforcesApiKeyAndRateLimitAndSecurityHeaders() throws Exception {
        ApiSecurityFilter filter = new ApiSecurityFilter(
                new ApiSecurityProperties("secret-123", true, 2, 2, 4096L)
        );
        FilterChain noop = (req, res) -> ((MockHttpServletResponse) res).setStatus(200);

        // Missing API key -> 401 + WWW-Authenticate + security headers
        MockHttpServletRequest unauth = jsonPost("/trips/plan");
        MockHttpServletResponse unauthRes = new MockHttpServletResponse();
        filter.doFilter(unauth, unauthRes, noop);
        assertThat(unauthRes.getStatus()).isEqualTo(401);
        assertThat(unauthRes.getHeader("WWW-Authenticate")).isEqualTo(ApiSecurityFilter.WWW_AUTHENTICATE_VALUE);
        assertThat(unauthRes.getHeader("X-Content-Type-Options")).isEqualTo("nosniff");
        assertThat(unauthRes.getHeader("X-Frame-Options")).isEqualTo("DENY");
        assertThat(unauthRes.getHeader("Referrer-Policy")).isEqualTo("no-referrer");
        assertThat(unauthRes.getHeader("Permissions-Policy")).contains("geolocation=()");
        assertThat(unauthRes.getHeader("Cross-Origin-Resource-Policy")).isEqualTo("same-origin");
        assertThat(unauthRes.getHeader("Cross-Origin-Opener-Policy")).isEqualTo("same-origin");
        assertThat(unauthRes.getHeader("Content-Security-Policy")).isEqualTo(ApiSecurityFilter.API_CSP);
        assertThat(unauthRes.getHeader("Cache-Control")).isEqualTo("no-store");
        assertThat(unauthRes.getHeader("Expires")).isEqualTo("0");
        assertThat(unauthRes.getHeader("Strict-Transport-Security")).isNull();
        assertThat(unauthRes.getContentAsString()).doesNotContain("secret-123");

        // First 2 valid requests -> 200
        for (int i = 0; i < 2; i++) {
            MockHttpServletRequest ok = jsonPost("/trips/plan");
            ok.addHeader("X-API-Key", "secret-123");
            MockHttpServletResponse okRes = new MockHttpServletResponse();
            filter.doFilter(ok, okRes, noop);
            assertThat(okRes.getStatus()).isEqualTo(200);
            assertThat(okRes.getHeader("X-RateLimit-Limit")).isEqualTo("2");
            assertThat(okRes.getHeader("X-RateLimit-Remaining")).isEqualTo(String.valueOf(1 - i));
        }

        // 3rd request within window -> 429 + Retry-After
        MockHttpServletRequest limited = jsonPost("/trips/plan");
        limited.addHeader("X-API-Key", "secret-123");
        MockHttpServletResponse limitedRes = new MockHttpServletResponse();
        filter.doFilter(limited, limitedRes, noop);
        assertThat(limitedRes.getStatus()).isEqualTo(429);
        assertThat(limitedRes.getHeader("Retry-After")).isNotBlank();
        assertThat(limitedRes.getHeader("X-RateLimit-Remaining")).isEqualTo("0");
    }

    @Test
    void filter_rejectsNearMissDuplicateOversizedAndMalformedApiKeys() throws Exception {
        ApiSecurityFilter filter = new ApiSecurityFilter(
                new ApiSecurityProperties("secret-123", true, 5, 10, 4096L)
        );
        FilterChain noop = (req, res) -> ((MockHttpServletResponse) res).setStatus(200);

        // Near-miss keys (same length, prefix, case, extra space)
        for (String badKey : new String[]{
                "secret-124",
                "secret-12",
                "SECRET-123",
                " secret-123",
                "secret-123 ",
                "k".repeat(257),
                "secret-123\r\nInjected: true"
        }) {
            MockHttpServletRequest req = jsonPost("/trips/plan");
            req.addHeader("X-API-Key", badKey);
            MockHttpServletResponse res = new MockHttpServletResponse();
            filter.doFilter(req, res, noop);
            assertThat(res.getStatus()).as("Expected 401 for key: %s", badKey).isEqualTo(401);
            assertThat(res.getHeader("WWW-Authenticate")).isNotBlank();
        }

        // Duplicate X-API-Key headers -> 401
        MockHttpServletRequest dup = jsonPost("/trips/plan");
        dup.addHeader("X-API-Key", "secret-123");
        dup.addHeader("X-API-Key", "secret-123");
        MockHttpServletResponse dupRes = new MockHttpServletResponse();
        filter.doFilter(dup, dupRes, noop);
        assertThat(dupRes.getStatus()).isEqualTo(401);
    }

    @Test
    void filter_rejectsApiKeyInQueryParamsOrCookies() throws Exception {
        ApiSecurityFilter filter = new ApiSecurityFilter(
                new ApiSecurityProperties("secret-123", true, 5, 10, 4096L)
        );
        FilterChain noop = (req, res) -> ((MockHttpServletResponse) res).setStatus(200);

        for (String query : new String[]{
                "api_key=secret-123",
                "APIKEY=secret-123",
                "x-api-key=secret-123",
                "token=secret-123"
        }) {
            MockHttpServletRequest req = jsonPost("/trips/plan");
            req.setQueryString(query);
            req.addHeader("X-API-Key", "secret-123");
            MockHttpServletResponse res = new MockHttpServletResponse();
            filter.doFilter(req, res, noop);
            assertThat(res.getStatus()).as("Expected 401 for query: %s", query).isEqualTo(401);
            assertThat(res.getContentAsString()).contains("query parameters or cookies");
        }

        MockHttpServletRequest cookieReq = jsonPost("/trips/plan");
        cookieReq.addHeader("X-API-Key", "secret-123");
        cookieReq.setCookies(new Cookie("X-API-Key", "secret-123"));
        MockHttpServletResponse cookieRes = new MockHttpServletResponse();
        filter.doFilter(cookieReq, cookieRes, noop);
        assertThat(cookieRes.getStatus()).isEqualTo(401);
        assertThat(cookieRes.getContentAsString()).contains("query parameters or cookies");
    }

    @Test
    void filter_throttlesRepeatedAuthFailuresWithoutBlockingValidClient() throws Exception {
        ApiSecurityFilter filter = new ApiSecurityFilter(
                new ApiSecurityProperties("secret-123", true, 5, 5, 4096L)
        );
        FilterChain noop = (req, res) -> ((MockHttpServletResponse) res).setStatus(200);

        // First 20 invalid attempts from attacker IP -> 401
        for (int i = 0; i < 20; i++) {
            MockHttpServletRequest bad = jsonPost("/trips/plan");
            bad.setRemoteAddr("198.51.100.9");
            bad.addHeader("X-API-Key", "wrong-" + i);
            MockHttpServletResponse badRes = new MockHttpServletResponse();
            filter.doFilter(bad, badRes, noop);
            assertThat(badRes.getStatus()).isEqualTo(401);
        }

        // 21st invalid attempt -> 429 + Retry-After
        MockHttpServletRequest flood = jsonPost("/trips/plan");
        flood.setRemoteAddr("198.51.100.9");
        flood.addHeader("X-API-Key", "wrong-21");
        MockHttpServletResponse floodRes = new MockHttpServletResponse();
        filter.doFilter(flood, floodRes, noop);
        assertThat(floodRes.getStatus()).isEqualTo(429);
        assertThat(floodRes.getHeader("Retry-After")).isNotBlank();

        // Legitimate client with valid key is unaffected
        MockHttpServletRequest valid = jsonPost("/trips/plan");
        valid.setRemoteAddr("203.0.113.1");
        valid.addHeader("X-API-Key", "secret-123");
        MockHttpServletResponse validRes = new MockHttpServletResponse();
        filter.doFilter(valid, validRes, noop);
        assertThat(validRes.getStatus()).isEqualTo(200);
    }

    @Test
    void filter_handlesForwardedForSafelyAgainstSpoofing() throws Exception {
        // When trustForwardedFor=false, spoofed X-Forwarded-For is ignored
        ApiSecurityFilter untrustedFilter = new ApiSecurityFilter(
                new ApiSecurityProperties("", false, 5, 1, 4096L)
        );
        FilterChain noop = (req, res) -> ((MockHttpServletResponse) res).setStatus(200);

        MockHttpServletRequest first = jsonPost("/trips/plan");
        first.setRemoteAddr("10.0.0.5");
        first.addHeader("X-Forwarded-For", "1.1.1.1");
        MockHttpServletResponse firstRes = new MockHttpServletResponse();
        untrustedFilter.doFilter(first, firstRes, noop);
        assertThat(firstRes.getStatus()).isEqualTo(200);

        // Same remoteAddr with different spoofed XFF must still be rate-limited!
        MockHttpServletRequest spoofed = jsonPost("/trips/plan");
        spoofed.setRemoteAddr("10.0.0.5");
        spoofed.addHeader("X-Forwarded-For", "2.2.2.2");
        MockHttpServletResponse spoofedRes = new MockHttpServletResponse();
        untrustedFilter.doFilter(spoofed, spoofedRes, noop);
        assertThat(spoofedRes.getStatus()).isEqualTo(429);

        // When trustForwardedFor=true with trusted proxy, walk right-to-left skipping trusted proxies
        ApiSecurityFilter trustedFilter = new ApiSecurityFilter(
                new ApiSecurityProperties("", false, 5, 10, 4096L, true, Set.of("10.0.0.1", "10.0.0.2"), false, 100)
        );
        MockHttpServletRequest viaProxy = jsonPost("/trips/plan");
        viaProxy.setRemoteAddr("10.0.0.1");
        viaProxy.addHeader("X-Forwarded-For", "6.6.6.6, 203.0.113.42, 10.0.0.2");
        assertThat(trustedFilter.resolveClientIp(viaProxy)).isEqualTo("203.0.113.42");

        // Direct client NOT in trustedProxies cannot spoof XFF
        MockHttpServletRequest direct = jsonPost("/trips/plan");
        direct.setRemoteAddr("198.51.100.7");
        direct.addHeader("X-Forwarded-For", "203.0.113.42");
        assertThat(trustedFilter.resolveClientIp(direct)).isEqualTo("198.51.100.7");

        // Malformed / injected XFF falls back to remoteAddr
        MockHttpServletRequest badXff = jsonPost("/trips/plan");
        badXff.setRemoteAddr("10.0.0.1");
        badXff.addHeader("X-Forwarded-For", "not-an-ip");
        assertThat(trustedFilter.resolveClientIp(badXff)).isEqualTo("10.0.0.1");
    }

    @Test
    void filter_normalizesPathsAndBlocksTraversalAndDisallowedMethods() throws Exception {
        ApiSecurityFilter filter = new ApiSecurityFilter(
                new ApiSecurityProperties("secret-123", true, 5, 10, 4096L)
        );
        FilterChain noop = (req, res) -> ((MockHttpServletResponse) res).setStatus(200);

        // Path obfuscation attempts must still hit auth -> 401
        for (String path : new String[]{"/trips;v=1/plan", "//trips/plan", "/trips/./plan", "/TRIPS/plan"}) {
            MockHttpServletRequest req = jsonPost(path);
            MockHttpServletResponse res = new MockHttpServletResponse();
            filter.doFilter(req, res, noop);
            assertThat(res.getStatus()).as("Expected 401 for path: %s", path).isEqualTo(401);
        }

        // Unsafe encoded path sequences -> 400
        for (String uri : new String[]{"/trips%2fplan", "/trips%00/plan", "/trips%5cplan"}) {
            MockHttpServletRequest req = new MockHttpServletRequest("POST", uri);
            req.setServletPath("");
            MockHttpServletResponse res = new MockHttpServletResponse();
            filter.doFilter(req, res, noop);
            assertThat(res.getStatus()).as("Expected 400 for URI: %s", uri).isEqualTo(400);
        }

        // TRACE / TRACK blocked with 405
        for (String method : new String[]{"TRACE", "TRACK"}) {
            MockHttpServletRequest req = new MockHttpServletRequest(method, "/trips/plan");
            req.setServletPath("/trips/plan");
            MockHttpServletResponse res = new MockHttpServletResponse();
            filter.doFilter(req, res, noop);
            assertThat(res.getStatus()).as("Expected 405 for method: %s", method).isEqualTo(405);
            assertThat(res.getHeader("Allow")).isNotBlank();
        }
    }

    @Test
    void filter_enforcesJsonContentTypeAndValidContentLength() throws Exception {
        ApiSecurityFilter filter = new ApiSecurityFilter(
                new ApiSecurityProperties("secret-123", true, 5, 10, 4096L)
        );
        FilterChain noop = (req, res) -> ((MockHttpServletResponse) res).setStatus(200);

        for (String contentType : new String[]{null, "", "text/plain", "application/x-www-form-urlencoded", "not/a/valid/type"}) {
            MockHttpServletRequest req = new MockHttpServletRequest("POST", "/trips/plan");
            req.setServletPath("/trips/plan");
            req.addHeader("X-API-Key", "secret-123");
            if (contentType != null) {
                req.setContentType(contentType);
            }
            req.setContent("{}".getBytes(StandardCharsets.UTF_8));
            MockHttpServletResponse res = new MockHttpServletResponse();
            filter.doFilter(req, res, noop);
            assertThat(res.getStatus()).as("Expected 415 for Content-Type: %s", contentType).isEqualTo(415);
        }

        // Charset parameter and +json subtype are allowed
        for (String okType : new String[]{"application/json; charset=UTF-8", "application/merge-patch+json"}) {
            MockHttpServletRequest req = jsonPost("/trips/plan");
            req.setContentType(okType);
            req.addHeader("X-API-Key", "secret-123");
            MockHttpServletResponse res = new MockHttpServletResponse();
            filter.doFilter(req, res, noop);
            assertThat(res.getStatus()).as("Expected 200 for Content-Type: %s", okType).isEqualTo(200);
        }

        // Negative invalid Content-Length (< -1) -> 400
        MockHttpServletRequest badLen = new MockHttpServletRequest("POST", "/trips/plan") {
            @Override
            public long getContentLengthLong() {
                return -2L;
            }
        };
        badLen.setServletPath("/trips/plan");
        badLen.setContentType(MediaType.APPLICATION_JSON_VALUE);
        badLen.addHeader("X-API-Key", "secret-123");
        MockHttpServletResponse badLenRes = new MockHttpServletResponse();
        filter.doFilter(badLen, badLenRes, noop);
        assertThat(badLenRes.getStatus()).isEqualTo(400);
    }

    @Test
    void filter_emitsRfc7807ProblemJsonAndSanitizedRequestId() throws Exception {
        ApiSecurityFilter filter = new ApiSecurityFilter(
                new ApiSecurityProperties("secret-123", true, 5, 10, 4096L)
        );
        FilterChain noop = (req, res) -> ((MockHttpServletResponse) res).setStatus(200);

        // Safe X-Request-Id echoed on 415 problem+json response
        MockHttpServletRequest badCt = new MockHttpServletRequest("POST", "/trips/plan");
        badCt.setServletPath("/trips/plan");
        badCt.addHeader("X-API-Key", "secret-123");
        badCt.addHeader("X-Request-Id", "req-abc_123.ok");
        badCt.setContentType(MediaType.TEXT_PLAIN_VALUE);
        badCt.setContent("{}".getBytes(StandardCharsets.UTF_8));
        MockHttpServletResponse badCtRes = new MockHttpServletResponse();
        filter.doFilter(badCt, badCtRes, noop);

        assertThat(badCtRes.getStatus()).isEqualTo(415);
        assertThat(badCtRes.getContentType()).startsWith(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        assertThat(badCtRes.getHeader("X-Request-Id")).isEqualTo("req-abc_123.ok");
        assertThat(badCtRes.getContentAsString())
                .contains("\"type\":\"about:blank\"")
                .contains("\"title\":\"Unsupported Media Type\"")
                .contains("\"status\":415")
                .contains("\"detail\":\"Content-Type must be application/json.\"")
                .contains("\"requestId\":\"req-abc_123.ok\"");

        // Fallback to X-Correlation-Id when X-Request-Id absent
        MockHttpServletRequest corrReq = jsonPost("/trips/plan");
        corrReq.addHeader("X-Correlation-Id", "corr-999");
        MockHttpServletResponse corrRes = new MockHttpServletResponse();
        filter.doFilter(corrReq, corrRes, noop);
        assertThat(corrRes.getStatus()).isEqualTo(401);
        assertThat(corrRes.getHeader("X-Request-Id")).isEqualTo("corr-999");
        assertThat(corrRes.getContentAsString()).contains("\"requestId\":\"corr-999\"");

        // Unsafe X-Request-Id replaced with a clean UUID
        MockHttpServletRequest unsafeReq = jsonPost("/trips/plan");
        unsafeReq.addHeader("X-Request-Id", "bad id\r\ninjected");
        MockHttpServletResponse unsafeRes = new MockHttpServletResponse();
        filter.doFilter(unsafeReq, unsafeRes, noop);
        assertThat(unsafeRes.getStatus()).isEqualTo(401);
        String generatedId = unsafeRes.getHeader("X-Request-Id");
        assertThat(generatedId)
                .matches("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$");
        assertThat(unsafeRes.getContentAsString()).contains("\"requestId\":\"" + generatedId + "\"");
    }

    @Test
    void filter_appliesTailoredCspAndHstsAppropriately() throws Exception {
        ApiSecurityFilter hstsFilter = new ApiSecurityFilter(
                new ApiSecurityProperties("secret-123", true, 5, 10, 4096L, false, Set.of(), true, 100)
        );
        FilterChain noop = (req, res) -> ((MockHttpServletResponse) res).setStatus(200);

        MockHttpServletRequest scalarReq = new MockHttpServletRequest("GET", "/scalar");
        scalarReq.setServletPath("/scalar");
        MockHttpServletResponse scalarRes = new MockHttpServletResponse();
        hstsFilter.doFilter(scalarReq, scalarRes, noop);
        assertThat(scalarRes.getHeader("Content-Security-Policy")).isEqualTo(ApiSecurityFilter.DOCS_CSP);
        assertThat(scalarRes.getHeader("Strict-Transport-Security")).isEqualTo(ApiSecurityFilter.HSTS_VALUE);

        // Plain HTTP with hstsEnabled=false emits no HSTS; secure request emits HSTS
        ApiSecurityFilter defaultFilter = new ApiSecurityFilter(
                new ApiSecurityProperties("secret-123", true, 5, 10, 4096L)
        );
        MockHttpServletRequest httpsReq = new MockHttpServletRequest("GET", "/v3/api-docs");
        httpsReq.setServletPath("/v3/api-docs");
        httpsReq.setSecure(true);
        MockHttpServletResponse httpsRes = new MockHttpServletResponse();
        defaultFilter.doFilter(httpsReq, httpsRes, noop);
        assertThat(httpsRes.getHeader("Content-Security-Policy")).isEqualTo(ApiSecurityFilter.API_CSP);
        assertThat(httpsRes.getHeader("Strict-Transport-Security")).isEqualTo(ApiSecurityFilter.HSTS_VALUE);
    }

    @Test
    void filter_rejectsOversizedBodyEvenWithoutContentLengthHeader() throws Exception {
        ApiSecurityFilter filter = new ApiSecurityFilter(
                new ApiSecurityProperties("secret-123", true, 2, 10, 1024L)
        );
        FilterChain noop = (req, res) -> ((MockHttpServletResponse) res).setStatus(200);

        byte[] oversized = new byte[1025];
        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/trips/plan") {
            @Override
            public long getContentLengthLong() {
                return -1L; // simulate chunked transfer encoding
            }
        };
        req.setServletPath("/trips/plan");
        req.setContentType(MediaType.APPLICATION_JSON_VALUE);
        req.addHeader("X-API-Key", "secret-123");
        req.setContent(oversized);
        MockHttpServletResponse res = new MockHttpServletResponse();

        filter.doFilter(req, res, noop);
        assertThat(res.getStatus()).isEqualTo(413);
    }

    @Test
    void filter_rejectsExcessConcurrentRequests() throws Exception {
        ApiSecurityFilter filter = new ApiSecurityFilter(
                new ApiSecurityProperties("secret-123", true, 1, 10, 4096L)
        );
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        FilterChain blocking = (req, res) -> {
            entered.countDown();
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
            ((MockHttpServletResponse) res).setStatus(200);
        };

        try (ExecutorService executor = Executors.newSingleThreadExecutor()) {
            MockHttpServletRequest first = jsonPost("/trips/plan");
            first.addHeader("X-API-Key", "secret-123");
            MockHttpServletResponse firstRes = new MockHttpServletResponse();

            Future<?> future = executor.submit(() -> {
                try {
                    filter.doFilter(first, firstRes, blocking);
                } catch (Exception ex) {
                    throw new RuntimeException(ex);
                }
            });

            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();

            MockHttpServletRequest second = jsonPost("/trips/plan");
            second.addHeader("X-API-Key", "secret-123");
            MockHttpServletResponse secondRes = new MockHttpServletResponse();
            filter.doFilter(second, secondRes, (req, res) -> ((MockHttpServletResponse) res).setStatus(200));
            assertThat(secondRes.getStatus()).isEqualTo(429);

            release.countDown();
            future.get(5, TimeUnit.SECONDS);
            assertThat(firstRes.getStatus()).isEqualTo(200);
        }
    }

    @Test
    void filter_rateLimitsByRemoteIpWhenAuthDisabled() throws Exception {
        ApiSecurityFilter filter = new ApiSecurityFilter(
                new ApiSecurityProperties("", false, 2, 1, 4096L)
        );
        FilterChain noop = (req, res) -> ((MockHttpServletResponse) res).setStatus(200);

        MockHttpServletRequest first = jsonPost("/trips/plan");
        first.setRemoteAddr("10.0.0.1");
        MockHttpServletResponse firstRes = new MockHttpServletResponse();
        filter.doFilter(first, firstRes, noop);
        assertThat(firstRes.getStatus()).isEqualTo(200);

        // Same IP over limit -> 429
        MockHttpServletRequest second = jsonPost("/trips/plan");
        second.setRemoteAddr("10.0.0.1");
        MockHttpServletResponse secondRes = new MockHttpServletResponse();
        filter.doFilter(second, secondRes, noop);
        assertThat(secondRes.getStatus()).isEqualTo(429);

        // Distinct IP still allowed
        MockHttpServletRequest otherIp = jsonPost("/trips/plan");
        otherIp.setRemoteAddr("10.0.0.2");
        MockHttpServletResponse otherRes = new MockHttpServletResponse();
        filter.doFilter(otherIp, otherRes, noop);
        assertThat(otherRes.getStatus()).isEqualTo(200);
    }

    @Test
    void filter_capsRateLimitBucketMapWithShortRetryAfter() throws Exception {
        ApiSecurityFilter filter = new ApiSecurityFilter(
                new ApiSecurityProperties("", false, 2, 5, 4096L),
                2
        );
        FilterChain noop = (req, res) -> ((MockHttpServletResponse) res).setStatus(200);

        for (String ip : new String[]{"10.0.0.1", "10.0.0.2"}) {
            MockHttpServletRequest req = jsonPost("/trips/plan");
            req.setRemoteAddr(ip);
            MockHttpServletResponse res = new MockHttpServletResponse();
            filter.doFilter(req, res, noop);
            assertThat(res.getStatus()).isEqualTo(200);
        }

        // 3rd distinct IP hits bucket cap -> 429 with short Retry-After (5s, not 60s)
        MockHttpServletRequest overflow = jsonPost("/trips/plan");
        overflow.setRemoteAddr("10.0.0.3");
        MockHttpServletResponse overflowRes = new MockHttpServletResponse();
        filter.doFilter(overflow, overflowRes, noop);
        assertThat(overflowRes.getStatus()).isEqualTo(429);
        assertThat(overflowRes.getHeader("Retry-After")).isEqualTo("5");
    }

    @Test
    void filter_rejectsExcessConcurrentRequestsBeforeReadingBody() throws Exception {
        ApiSecurityFilter filter = new ApiSecurityFilter(
                new ApiSecurityProperties("secret-123", true, 1, 10, 4096L)
        );
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        FilterChain blocking = (req, res) -> {
            entered.countDown();
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
            ((MockHttpServletResponse) res).setStatus(200);
        };

        try (ExecutorService executor = Executors.newSingleThreadExecutor()) {
            MockHttpServletRequest first = jsonPost("/trips/plan");
            first.addHeader("X-API-Key", "secret-123");
            MockHttpServletResponse firstRes = new MockHttpServletResponse();
            Future<?> future = executor.submit(() -> {
                try {
                    filter.doFilter(first, firstRes, blocking);
                } catch (Exception ex) {
                    throw new RuntimeException(ex);
                }
            });

            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();

            MockHttpServletRequest second = new MockHttpServletRequest("POST", "/trips/plan") {
                @Override
                public ServletInputStream getInputStream() {
                    throw new AssertionError("Body stream must not be read when concurrency limit is exhausted.");
                }
            };
            second.setServletPath("/trips/plan");
            second.setContentType(MediaType.APPLICATION_JSON_VALUE);
            second.addHeader("X-API-Key", "secret-123");
            MockHttpServletResponse secondRes = new MockHttpServletResponse();
            filter.doFilter(second, secondRes, (req, res) -> ((MockHttpServletResponse) res).setStatus(200));
            assertThat(secondRes.getStatus()).isEqualTo(429);

            release.countDown();
            future.get(5, TimeUnit.SECONDS);
        }
    }
}
