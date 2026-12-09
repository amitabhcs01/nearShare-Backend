package com.nearshare.api.config;


import jakarta.annotation.PreDestroy;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 1) // Runs early before heavy processing/security
public class RateLimitingFilter extends OncePerRequestFilter {

    private static final int MAX_REQUESTS_PER_WINDOW = 120;
    private static final long WINDOW_SIZE_MS = 60_000L; // Exact 60 seconds
    private static final int MAX_TRACKED_IPS = 100_000; // Hard cap against DDoS OOM

    private final ConcurrentHashMap<String, RateLimitInfo> ipRequestCounts = new ConcurrentHashMap<>();
    private final ScheduledExecutorService cleanupScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "rate-limit-cleanup");
        t.setDaemon(true);
        return t;
    });

    public RateLimitingFilter() {
        // Every 1 minute, purge expired IP entries to prevent memory leaks
        cleanupScheduler.scheduleAtFixedRate(this::evictExpiredEntries, 1, 1, TimeUnit.MINUTES);
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        // Don't rate-limit CORS preflight OPTIONS requests or health checks
        return HttpMethod.OPTIONS.matches(request.getMethod())
                || "/actuator/health".equals(request.getRequestURI());
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {

        String clientIp = extractClientIp(request);
        long now = System.currentTimeMillis();

        // Emergency safeguard if under massive spoofed-IP DDoS
        if (ipRequestCounts.size() >= MAX_TRACKED_IPS && !ipRequestCounts.containsKey(clientIp)) {
            evictExpiredEntries();
        }

        RateLimitInfo info = ipRequestCounts.compute(clientIp, (key, existing) -> {
            if (existing == null || (now - existing.windowStart) >= WINDOW_SIZE_MS) {
                return new RateLimitInfo(now, new AtomicInteger(1));
            }
            existing.count.incrementAndGet();
            return existing;
        });

        int currentCount = info.count.get();
        int remaining = Math.max(0, MAX_REQUESTS_PER_WINDOW - currentCount);
        long resetAfterSeconds = Math.max(1, (WINDOW_SIZE_MS - (now - info.windowStart)) / 1000);

        // Attach standard rate-limit headers
        response.setHeader("X-RateLimit-Limit", String.valueOf(MAX_REQUESTS_PER_WINDOW));
        response.setHeader("X-RateLimit-Remaining", String.valueOf(remaining));

        if (currentCount > MAX_REQUESTS_PER_WINDOW) {
            response.setStatus(HttpStatus.TOO_MANY_REQUESTS.value()); // 429
            response.setHeader("Retry-After", String.valueOf(resetAfterSeconds));
            response.setContentType("application/json");
            response.setCharacterEncoding("UTF-8");
            response.getWriter().write(
                "{\"error\":\"Too Many Requests\",\"message\":\"Rate limit exceeded. Try again in "
                + resetAfterSeconds + " seconds.\"}"
            );
            return;
        }

        filterChain.doFilter(request, response);
    }

    /**
     * Extracts real client IP behind reverse proxies (Nginx/Cloudflare/AWS)
     * while avoiding trivial multi-IP header spoofing.
     */
    private String extractClientIp(HttpServletRequest request) {
        String cfConnectingIp = request.getHeader("CF-Connecting-IP");
        if (isValidIp(cfConnectingIp)) {
            return cfConnectingIp.trim();
        }

        String xForwardedFor = request.getHeader("X-Forwarded-For");
        if (isValidIp(xForwardedFor)) {
            // Take the first IP in the chain (original client IP)
            return xForwardedFor.split(",")[0].trim();
        }

        String xRealIp = request.getHeader("X-Real-IP");
        if (isValidIp(xRealIp)) {
            return xRealIp.trim();
        }

        return request.getRemoteAddr();
    }

    private boolean isValidIp(String ip) {
        return ip != null && !ip.isBlank() && !"unknown".equalsIgnoreCase(ip.trim());
    }

    private void evictExpiredEntries() {
        long now = System.currentTimeMillis();
        ipRequestCounts.entrySet().removeIf(entry -> (now - entry.getValue().windowStart) >= WINDOW_SIZE_MS);
    }

    @PreDestroy
    public void shutdown() {
        cleanupScheduler.shutdownNow();
    }

    private static class RateLimitInfo {
        final long windowStart;
        final AtomicInteger count;

        RateLimitInfo(long windowStart, AtomicInteger count) {
            this.windowStart = windowStart;
            this.count = count;
        }
    }
}
