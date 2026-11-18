package com.investmanager.api.auth.lifecycle;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.*;
import org.springframework.core.annotation.Order;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.client.registration.*;
import org.springframework.security.oauth2.client.web.*;
import org.springframework.security.oauth2.core.*;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.security.web.SecurityFilterChain;

@Configuration
@ConditionalOnProperty(name="investment.auth.google-enabled",havingValue="true")
public class GoogleSecurityConfig {
    @Bean
    ClientRegistrationRepository googleClients(@Value("${GOOGLE_CLIENT_ID}") String id,
            @Value("${GOOGLE_CLIENT_SECRET}") String secret,
            @Value("${GOOGLE_REDIRECT_URI:http://localhost:8080/login/oauth2/code/google}") String redirect) {
        return new InMemoryClientRegistrationRepository(ClientRegistration.withRegistrationId("google")
                .clientId(id).clientSecret(secret).clientName("Google")
                .clientAuthenticationMethod(ClientAuthenticationMethod.CLIENT_SECRET_BASIC)
                .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
                .redirectUri(redirect).scope("openid","email","profile")
                .authorizationUri("https://accounts.google.com/o/oauth2/v2/auth")
                .tokenUri("https://oauth2.googleapis.com/token")
                .jwkSetUri("https://www.googleapis.com/oauth2/v3/certs")
                .issuerUri("https://accounts.google.com")
                .userInfoUri("https://openidconnect.googleapis.com/v1/userinfo")
                .userNameAttributeName("sub").build());
    }
    @Bean @Order(1)
    SecurityFilterChain googleChain(HttpSecurity http,ClientRegistrationRepository clients,
            GoogleAccountService accounts,AuthRateLimiter limiter,
            @Value("${investment.auth.frontend-url:http://localhost:5173}") String frontend) throws Exception {
        String target=frontend.replaceAll("/+$","");
        var resolver=new DefaultOAuth2AuthorizationRequestResolver(clients,"/oauth2/authorization");
        resolver.setAuthorizationRequestCustomizer(OAuth2AuthorizationRequestCustomizers.withPkce());
        http.securityMatcher("/oauth2/**","/login/oauth2/**")
            .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.IF_REQUIRED))
            .authorizeHttpRequests(a -> a.anyRequest().permitAll())
            .addFilterBefore(new org.springframework.web.filter.OncePerRequestFilter() {
                @Override protected void doFilterInternal(jakarta.servlet.http.HttpServletRequest request,
                        jakarta.servlet.http.HttpServletResponse response,jakarta.servlet.FilterChain chain)
                        throws java.io.IOException,jakarta.servlet.ServletException {
                    try { limiter.check("google",request.getRemoteAddr(),null); }
                    catch (AccountException failure) { response.sendRedirect(target+"/login?error=google"); return; }
                    chain.doFilter(request,response);
                }
            }, OAuth2AuthorizationRequestRedirectFilter.class)
            .oauth2Login(o -> o.authorizationEndpoint(a -> a.authorizationRequestResolver(resolver))
                .successHandler((request,response,authentication) -> {
                    try {
                        var user=accounts.resolve((OidcUser)authentication.getPrincipal());
                        var old=request.getSession(false); if(old!=null) old.invalidate();
                        var session=request.getSession(true); session.setMaxInactiveInterval(120);
                        session.setAttribute(GoogleLoginController.PENDING,new GoogleLoginController.PendingLogin(
                                user.getId(),user.getAuthVersion(),java.time.Instant.now().plusSeconds(120)));
                        response.sendRedirect(target+"/auth/google");
                    } catch (RuntimeException failure) {
                        var session=request.getSession(false); if(session!=null) session.invalidate();
                        response.sendRedirect(target+"/login?error=google");
                    }
                })
                .failureHandler((request,response,failure) -> {
                    var session=request.getSession(false); if(session!=null) session.invalidate();
                    response.sendRedirect(target+"/login?error=google");
                }));
        return http.build();
    }
}
