package com.investmanager.api.shared.config;

import org.junit.jupiter.api.Test;
import org.springframework.boot.Banner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.context.ConfigurableApplicationContext;

import java.security.SecureRandom;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class EnvironmentGuardTest {
    // No auto-configuration, component scan, database, or network. Load actual YAML and spring.factories.
    static class EmptyApplication {}

    private ConfigurableApplicationContext start(Map<String, Object> overrides) {
        var app = new SpringApplication(EmptyApplication.class);
        var env = new StandardEnvironment();
        env.getPropertySources().remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
        env.getPropertySources().remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
        env.getPropertySources().addFirst(new MapPropertySource("synthetic", overrides));
        app.setEnvironment(env);
        app.setWebApplicationType(WebApplicationType.NONE);
        app.setRegisterShutdownHook(false);
        app.setLogStartupInfo(false);
        app.setBannerMode(Banner.Mode.OFF);
        return app.run();
    }

    private Map<String, Object> production() {
        var config = new HashMap<String, Object>();
        config.put("spring.profiles.active", "prod");
        config.put("DB_URL", "jdbc:postgresql://postgres:5432/isolated");
        config.put("DB_USERNAME", "app_runtime");
        config.put("DB_PASSWORD", "fixture-runtime-02389");
        config.put("FLYWAY_USER", "app_migration");
        config.put("FLYWAY_PASSWORD", "fixture-migration-02389");
        config.put("REDIS_HOST", "redis");
        config.put("REDIS_PASSWORD", "fixture-cache-02389");
        config.put("JWT_SECRET", Base64.getEncoder().encodeToString(new SecureRandom().generateSeed(32)));
        config.put("AUTH_FRONTEND_URL", "https://app.example.test");
        config.put("SMTP_HOST", "smtp.example.test");
        config.put("SMTP_USERNAME", "simulation");
        config.put("SMTP_PASSWORD", "fixture-mail-02389");
        config.put("AUTH_MAIL_FROM", "no-reply@example.test");
        config.put("BRAPI_TOKEN", "fixture-offline");
        return config;
    }

    @Test
    void testDefaultsNeverUseDevDatabaseOrExternalUrls() {
        try (var context = start(Map.of())) {
            var env = context.getEnvironment();
            assertThat(env.getActiveProfiles()).containsExactly("test");
            assertThat(env.getProperty("spring.datasource.url")).startsWith("jdbc:postgresql://127.0.0.1:1/");
            assertThat(env.getProperty("brapi.base-url")).isEqualTo("http://127.0.0.1:1");
        }
    }

    @Test
    void localOverridesTakePrecedenceAndKeepLocalCookies() {
        try (var context = start(Map.of("spring.profiles.active", "dev", "DB_USERNAME", "ide_user",
                "POSTGRES_USER", "docker_user", "POSTGRES_PASSWORD", "docker_fixture", "DB_URL", "jdbc:fixture"))) {
            var env = context.getEnvironment();
            assertThat(env.getProperty("spring.datasource.username")).isEqualTo("ide_user");
            assertThat(env.getProperty("spring.datasource.password")).isEqualTo("docker_fixture");
            assertThat(env.getProperty("spring.datasource.url")).isEqualTo("jdbc:fixture");
            assertThat(env.getProperty("server.servlet.session.cookie.secure")).isEqualTo("false");
        }
    }

    @Test
    void productionAliasLoadsSeparateCredentialsWithoutPollingProviders() {
        var config = production();
        config.put("spring.profiles.active", "production");
        try (var context = start(config)) {
            var env = context.getEnvironment();
            assertThat(env.getActiveProfiles()).contains("prod");
            assertThat(env.getProperty("spring.flyway.user")).isEqualTo("app_migration");
            assertThat(env.getProperty("spring.datasource.username")).isEqualTo("app_runtime");
            assertThat(env.getProperty("spring.flyway.url")).isEqualTo(env.getProperty("spring.datasource.url"));
            assertThat(env.getProperty("server.servlet.session.cookie.secure")).isEqualTo("true");
        }
    }

    @Test
    void missingConfigurationFailsOnStartupWithoutPrintingValues() {
        assertThatThrownBy(() -> start(Map.of("spring.profiles.active", "prod", "DB_PASSWORD", "private-marker")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContainingAll("DB_USERNAME", "FLYWAY_USER", "JWT_SECRET", "AUTH_FRONTEND_URL",
                        "REDIS_PASSWORD", "BRAPI_TOKEN", "SMTP_HOST")
                .hasMessageNotContaining("private-marker");
    }

    @Test
    void rejectsUnsafeEffectiveOverridesIndividually() {
        try (var context = start(production())) {
            var values = new HashMap<String, Object>();
            context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("override", values));
            Map.ofEntries(
                    Map.entry("spring.datasource.url", "jdbc:postgresql://db:5432/app?password=private-marker"),
                    Map.entry("spring.datasource.username", "postgres"),
                    Map.entry("spring.flyway.user", "app_runtime"),
                    Map.entry("spring.flyway.password", "fixture-runtime-02389"),
                    Map.entry("spring.flyway.clean-disabled", "false"),
                    Map.entry("spring.data.redis.url", "redis://localhost"),
                    Map.entry("spring.data.redis.password", "private-marker"),
                    Map.entry("investment.auth.frontend-url", "https://app.example.test/redirect"),
                    Map.entry("server.servlet.session.cookie.secure", "false"),
                    Map.entry("server.servlet.session.cookie.http-only", "false"),
                    Map.entry("server.servlet.session.cookie.same-site", "none"),
                    Map.entry("spring.mail.properties.mail.smtp.starttls.required", "false"),
                    Map.entry("jwt.secret", "MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY="),
                    Map.entry("jwt.expiration", "0"),
                    Map.entry("brapi.base-url", "https://brapi.dev.example.test"),
                    Map.entry("brapi.token", " "),
                    Map.entry("coingecko.base-url", "http://api.coingecko.com/api/v3"),
                    Map.entry("investment.market.hg-url", "https://api.hgbrasil.com"),
                    Map.entry("investment.auth.google-enabled", "true")
            ).forEach((name, value) -> {
                values.clear();
                values.put(name, value);
                assertThatThrownBy(() -> new EnvironmentGuard().initialize(context)).as(name)
                        .isInstanceOf(IllegalStateException.class).hasMessageNotContaining("private-marker");
            });
            for (String origin : new String[]{"*", "http://app.example.test", "https://localhost",
                    "https://user@app.example.test", "https://app.example.test?x"}) {
                values.clear();
                values.put("investment.auth.frontend-url", origin);
                assertThatThrownBy(() -> new EnvironmentGuard().initialize(context)).hasMessageContaining("AUTH_FRONTEND_URL");
            }
        }
    }

    @Test
    void optionalProvidersRequireTrustedEndpointsAndCredentialsWhenEnabled() {
        var config = production();
        config.put("GOOGLE_LOGIN_ENABLED", "true");
        config.put("GOOGLE_CLIENT_ID", "fixture-client");
        config.put("GOOGLE_CLIENT_SECRET", "fixture-client-secret");
        config.put("GOOGLE_REDIRECT_URI", "https://api.example.test/login/oauth2/code/google");
        config.put("investment.market.hg-url", "https://api.hgbrasil.com");
        config.put("investment.market.hg-key", "fixture-key");
        try (var context = start(config)) {
            var env = context.getEnvironment();
            var values = new HashMap<String, Object>();
            env.getPropertySources().addFirst(new MapPropertySource("override", values));
            values.put("GOOGLE_REDIRECT_URI", "http://api.example.test/login/oauth2/code/google");
            values.put("investment.market.hg-key", "");
            assertThatThrownBy(() -> new EnvironmentGuard().initialize(context))
                    .hasMessageContainingAll("GOOGLE_REDIRECT_URI", "investment.market.hg-key");
        }
    }

    @Test
    void mixedProfilesAreRejected() {
        assertThatThrownBy(() -> start(Map.of("spring.profiles.active", "test,prod")))
                .hasMessageContaining("Perfis incompatíveis");
    }
}
