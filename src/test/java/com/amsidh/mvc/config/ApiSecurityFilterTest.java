package com.amsidh.mvc.config;

import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ApiSecurityFilterTest {

    @Test
    void properties_failClosedWhenRequireApiKeyWithoutKey() {
        assertThatThrownBy(() -> new ApiSecurityProperties("", true, 5, 10, 65536L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("trip.security.api-key");
    }

    @Test
    void filter_enforcesApiKeyAndRateLimitAndSecurityHeaders() throws Exception {
        ApiSecurityFilter filter = new ApiSecurityFilter(
                new ApiSecurityProperties("secret-123", true, 2, 2, 4096L)
        );
        FilterChain noop = (req, res) -> ((MockHttpServletResponse) res).setStatus(200);

        // Missing API key -> 401
        MockHttpServletRequest unauth = new MockHttpServletRequest("POST", "/trips/plan");
        unauth.setServletPath("/trips/plan");
        unauth.setContent("{}".getBytes(StandardCharsets.UTF_8));
        MockHttpServletResponse unauthRes = new MockHttpServletResponse();
        filter.doFilter(unauth, unauthRes, noop);
        assertThat(unauthRes.getStatus()).isEqualTo(401);
        assertThat(unauthRes.getHeader("X-Content-Type-Options")).isEqualTo("nosniff");
        assertThat(unauthRes.getHeader("X-Frame-Options")).isEqualTo("DENY");
        assertThat(unauthRes.getHeader("Cache-Control")).isEqualTo("no-store");

        // First 2 valid requests -> 200
        for (int i = 0; i < 2; i++) {
            MockHttpServletRequest ok = new MockHttpServletRequest("POST", "/trips/plan");
            ok.setServletPath("/trips/plan");
            ok.addHeader("X-API-Key", "secret-123");
            ok.setContent("{}".getBytes(StandardCharsets.UTF_8));
            MockHttpServletResponse okRes = new MockHttpServletResponse();
            filter.doFilter(ok, okRes, noop);
            assertThat(okRes.getStatus()).isEqualTo(200);
        }

        // 3rd request within window -> 429 + Retry-After
        MockHttpServletRequest limited = new MockHttpServletRequest("POST", "/trips/plan");
        limited.setServletPath("/trips/plan");
        limited.addHeader("X-API-Key", "secret-123");
        limited.setContent("{}".getBytes(StandardCharsets.UTF_8));
        MockHttpServletResponse limitedRes = new MockHttpServletResponse();
        filter.doFilter(limited, limitedRes, noop);
        assertThat(limitedRes.getStatus()).isEqualTo(429);
        assertThat(limitedRes.getHeader("Retry-After")).isNotBlank();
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
            MockHttpServletRequest first = new MockHttpServletRequest("POST", "/trips/plan");
            first.setServletPath("/trips/plan");
            first.addHeader("X-API-Key", "secret-123");
            first.setContent("{}".getBytes(StandardCharsets.UTF_8));
            MockHttpServletResponse firstRes = new MockHttpServletResponse();

            Future<?> future = executor.submit(() -> {
                try {
                    filter.doFilter(first, firstRes, blocking);
                } catch (Exception ex) {
                    throw new RuntimeException(ex);
                }
            });

            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();

            MockHttpServletRequest second = new MockHttpServletRequest("POST", "/trips/plan");
            second.setServletPath("/trips/plan");
            second.addHeader("X-API-Key", "secret-123");
            second.setContent("{}".getBytes(StandardCharsets.UTF_8));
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

        MockHttpServletRequest first = new MockHttpServletRequest("POST", "/trips/plan");
        first.setServletPath("/trips/plan");
        first.setRemoteAddr("10.0.0.1");
        first.setContent("{}".getBytes(StandardCharsets.UTF_8));
        MockHttpServletResponse firstRes = new MockHttpServletResponse();
        filter.doFilter(first, firstRes, noop);
        assertThat(firstRes.getStatus()).isEqualTo(200);

        // Same IP over limit -> 429
        MockHttpServletRequest second = new MockHttpServletRequest("POST", "/trips/plan");
        second.setServletPath("/trips/plan");
        second.setRemoteAddr("10.0.0.1");
        second.setContent("{}".getBytes(StandardCharsets.UTF_8));
        MockHttpServletResponse secondRes = new MockHttpServletResponse();
        filter.doFilter(second, secondRes, noop);
        assertThat(secondRes.getStatus()).isEqualTo(429);

        // Distinct IP still allowed
        MockHttpServletRequest otherIp = new MockHttpServletRequest("POST", "/trips/plan");
        otherIp.setServletPath("/trips/plan");
        otherIp.setRemoteAddr("10.0.0.2");
        otherIp.setContent("{}".getBytes(StandardCharsets.UTF_8));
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
            MockHttpServletRequest req = new MockHttpServletRequest("POST", "/trips/plan");
            req.setServletPath("/trips/plan");
            req.setRemoteAddr(ip);
            req.setContent("{}".getBytes(StandardCharsets.UTF_8));
            MockHttpServletResponse res = new MockHttpServletResponse();
            filter.doFilter(req, res, noop);
            assertThat(res.getStatus()).isEqualTo(200);
        }

        // 3rd distinct IP hits bucket cap -> 429 with short Retry-After (5s, not 60s)
        MockHttpServletRequest overflow = new MockHttpServletRequest("POST", "/trips/plan");
        overflow.setServletPath("/trips/plan");
        overflow.setRemoteAddr("10.0.0.3");
        overflow.setContent("{}".getBytes(StandardCharsets.UTF_8));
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
            MockHttpServletRequest first = new MockHttpServletRequest("POST", "/trips/plan");
            first.setServletPath("/trips/plan");
            first.addHeader("X-API-Key", "secret-123");
            first.setContent("{}".getBytes(StandardCharsets.UTF_8));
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
                public jakarta.servlet.ServletInputStream getInputStream() {
                    throw new AssertionError("Body stream must not be read when concurrency limit is exhausted.");
                }
            };
            second.setServletPath("/trips/plan");
            second.addHeader("X-API-Key", "secret-123");
            MockHttpServletResponse secondRes = new MockHttpServletResponse();
            filter.doFilter(second, secondRes, (req, res) -> ((MockHttpServletResponse) res).setStatus(200));
            assertThat(secondRes.getStatus()).isEqualTo(429);

            release.countDown();
            future.get(5, TimeUnit.SECONDS);
        }
    }
}
