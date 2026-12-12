package com.pulsepipe.security;

import com.pulsepipe.config.PulsePipeProperties;
import com.pulsepipe.monitoring.PulsePipeMetrics;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.time.Instant;

/**
 * Runs after authentication. Enforces request size limits on ingestion and per-caller rate limits
 * for ingestion and login.
 */
public class RequestGuardFilter extends OncePerRequestFilter {
    private final PulsePipeProperties props;
    private final TokenBucketRateLimiter ingestLimiter;
    private final TokenBucketRateLimiter loginLimiter;
    private final PulsePipeMetrics metrics;

    public RequestGuardFilter(PulsePipeProperties props) {
        this(props, null);
    }

    public RequestGuardFilter(PulsePipeProperties props, PulsePipeMetrics metrics) {
        this.props = props;
        this.metrics = metrics;
        this.ingestLimiter = new TokenBucketRateLimiter(props.rateLimit().ingestBurst(), props.rateLimit().ingestPerSecond());
        this.loginLimiter = new TokenBucketRateLimiter(props.rateLimit().loginPerMinute(), props.rateLimit().loginPerMinute() / 60d);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String path = request.getRequestURI();
        boolean post = "POST".equalsIgnoreCase(request.getMethod());
        if (post && path.startsWith("/api/v1/events")) {
            long length = request.getContentLengthLong();
            if (length > props.ingestion().maxRequestBytes()) {
                reject(response, 413, "PAYLOAD_TOO_LARGE", "Request body exceeds " + props.ingestion().maxRequestBytes() + " bytes");
                return;
            }
            if (props.rateLimit().enabled() && !ingestLimiter.tryAcquire("ingest:" + CurrentActor.name(), 1)) {
                recordRateLimitMetric("events");
                response.setHeader("Retry-After", "1");
                reject(response, 429, "RATE_LIMITED", "Ingestion rate limit exceeded");
                return;
            }
        }
        if (post && path.equals("/api/v1/auth/login") && props.rateLimit().enabled()
                && !loginLimiter.tryAcquire("login:" + request.getRemoteAddr(), 1)) {
            recordRateLimitMetric("login");
            response.setHeader("Retry-After", "60");
            reject(response, 429, "RATE_LIMITED", "Too many login attempts; try again later");
            return;
        }
        if (post && length(request) < 0) {
            // Chunked body: count bytes while reading instead of trusting a header.
            chain.doFilter(new SizeLimitedRequest(request, props.ingestion().maxRequestBytes()), response);
            return;
        }
        chain.doFilter(request, response);
    }

    private void recordRateLimitMetric(String endpoint) {
        if (metrics == null) return;
        try {
            metrics.recordRateLimitRejected(endpoint);
        } catch (RuntimeException ignored) {
            // Protect request guard filter from metric recording errors
        }
    }

    private static long length(HttpServletRequest request) {
        return request.getContentLengthLong();
    }

    static void reject(HttpServletResponse response, int status, String code, String message) throws IOException {
        response.setStatus(status);
        response.setContentType("application/json");
        response.getWriter().write("{\"timestamp\":\"" + Instant.now() + "\",\"status\":" + status
                + ",\"code\":\"" + code + "\",\"message\":\"" + message + "\",\"details\":[]}");
    }
}
