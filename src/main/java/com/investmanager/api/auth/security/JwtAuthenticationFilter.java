package com.investmanager.api.auth.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import java.util.Collections;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

@Component
public class JwtAuthenticationFilter extends OncePerRequestFilter {

    private final JwtService jwtService;
    private final com.investmanager.api.user.repository.UserRepository users;

    public JwtAuthenticationFilter(JwtService jwtService, com.investmanager.api.user.repository.UserRepository users) {
        this.jwtService = jwtService;
        this.users = users;
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain)
            throws ServletException, IOException {

        String authorizationHeader =
                request.getHeader("Authorization");

        if (authorizationHeader == null ||
                !authorizationHeader.startsWith("Bearer ")) {

            filterChain.doFilter(request, response);
            return;
        }

        String token =
                authorizationHeader.substring(7);

        if (jwtService.isTokenValid(token)) {

            String subject =
                    jwtService.extractSubject(token);

            com.investmanager.api.user.entity.User user = null;
            try { user = users.findById(Long.parseLong(subject)).orElse(null); }
            catch (NumberFormatException invalid) { /* Invalid subject is not an authenticated user. */ }
            if (user == null || !jwtService.isTokenValidForUser(token, user)) {
                filterChain.doFilter(request, response);
                return;
            }

            UsernamePasswordAuthenticationToken authentication =
                    new UsernamePasswordAuthenticationToken(
                            subject,
                            null,
                            user.isCotahistAdmin()
                                    ? org.springframework.security.core.authority.AuthorityUtils.createAuthorityList("COTAHIST_ADMIN")
                                    : Collections.emptyList()
                    );

            SecurityContextHolder
                    .getContext()
                    .setAuthentication(authentication);
        }

        filterChain.doFilter(request, response);
    }
}
