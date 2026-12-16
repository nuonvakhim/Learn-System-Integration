package com.example.systemintegration.observability;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * Step 9: every HTTP response says which trace it belongs to ({@code X-Trace-Id}). A client, a support ticket or an
 * error report can quote it, and you search for it in the logs or in Jaeger. It costs one header.
 * <p>
 * Must run INSIDE Boot's observation filter, which starts the request's span (see the registration order).
 */
class TraceIdResponseHeaderFilter extends OncePerRequestFilter {

    static final String HEADER = "X-Trace-Id";

    private final Tracer tracer;

    TraceIdResponseHeaderFilter(Tracer tracer) {
        this.tracer = tracer;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        Span span = tracer.currentSpan();
        if (span != null) {
            response.setHeader(HEADER, span.context().traceId()); // before the chain: the body may commit the response
        }
        chain.doFilter(request, response);
    }
}
