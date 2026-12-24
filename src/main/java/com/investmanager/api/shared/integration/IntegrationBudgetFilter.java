package com.investmanager.api.shared.integration;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import java.io.IOException;
import java.util.concurrent.TimeUnit;

@Component
public class IntegrationBudgetFilter extends OncePerRequestFilter {
    private static final ThreadLocal<Long> DEADLINE = new ThreadLocal<>();
    private final IntegrationProperties properties;
    public IntegrationBudgetFilter(IntegrationProperties properties) { this.properties = properties; }
    public static String trace() { return org.slf4j.MDC.get("dashboard"); }
    public static String period() { return org.slf4j.MDC.get("period"); }
    public static long remainingNanos(long operationNanos) {
        Long deadline = DEADLINE.get();
        return deadline == null ? operationNanos : Math.min(operationNanos, deadline - System.nanoTime());
    }
    @Override protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                              FilterChain chain) throws ServletException, IOException {
        DEADLINE.set(System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(properties.getRequestBudgetMs()));
        String trace = request.getHeader("X-Dashboard-Trace");
        if (trace == null || !trace.matches("[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}"))
            trace = java.util.UUID.randomUUID().toString();
        response.setHeader("X-Dashboard-Trace", trace);
        String period = "GET".equals(request.getMethod()) ? request.getParameter("period") : null;
        org.slf4j.MDC.put("dashboard", trace);
        org.slf4j.MDC.put("period", period != null && period.matches("[A-Z_]{3,16}") ? period : "CURRENT");
        try { chain.doFilter(request, response); }
        finally {
            DEADLINE.remove();
            org.slf4j.MDC.remove("dashboard");
            org.slf4j.MDC.remove("period");
        }
    }
}
