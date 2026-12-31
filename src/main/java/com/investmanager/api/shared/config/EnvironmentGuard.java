package com.investmanager.api.shared.config;

import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.Environment;

import java.net.URI;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import java.util.stream.IntStream;

/** Validates resolved properties before creating any datasource or running migrations. */
public final class EnvironmentGuard implements ApplicationContextInitializer<ConfigurableApplicationContext> {
    @Override
    public void initialize(ConfigurableApplicationContext context) {
        Environment env = context.getEnvironment();
        String[] active = env.getActiveProfiles();
        Set<String> profiles = Set.copyOf(Arrays.asList(active.length == 0 ? env.getDefaultProfiles() : active));
        if (profiles.equals(Set.of("dev"))) return;
        if (profiles.equals(Set.of("test")) && context.getResource("classpath:application-test.yaml").exists()) return;
        if (!profiles.equals(Set.of("prod")) && !profiles.equals(Set.of("production", "prod"))) {
            throw new IllegalStateException("Perfis incompatíveis. Selecione apenas dev, test ou prod.");
        }
        new Production(env).validate();
    }

    private static final class Production {
        private final Environment env;
        private final List<String> errors = new ArrayList<>();

        Production(Environment env) {
            this.env = env;
        }

        void validate() {
            database();
            authentication();
            integrations();
            if (!errors.isEmpty()) {
                // Never include rejected values or parser exceptions.
                throw new IllegalStateException("Configuração de produção ausente ou insegura: "
                        + String.join(", ", errors));
            }
        }

        private void database() {
            String url = value("spring.datasource.url");
            check("DB_URL", postgres(url));
            check("spring.flyway.url", url.equals(value("spring.flyway.url")));
            String user = value("spring.datasource.username");
            String migration = value("spring.flyway.user");
            check("DB_USERNAME", role(user));
            check("FLYWAY_USER", role(migration) && !migration.equalsIgnoreCase(user));
            String password = value("spring.datasource.password");
            String ddlPassword = value("spring.flyway.password");
            check("DB_PASSWORD", strong(password));
            check("FLYWAY_PASSWORD", strong(ddlPassword) && !ddlPassword.equals(password));
            for (String key : List.of("spring.datasource.hikari.jdbc-url", "spring.datasource.hikari.username",
                    "spring.datasource.hikari.password", "spring.datasource.jndi-name", "spring.data.redis.url")) {
                check(key, value(key).isEmpty());
            }
            requireTrue("spring.flyway.enabled", "spring.flyway.clean-disabled", "spring.flyway.validate-on-migrate");
            check("spring.jpa.hibernate.ddl-auto", "validate".equals(value("spring.jpa.hibernate.ddl-auto")));
            check("REDIS_HOST", host(value("spring.data.redis.host")));
            check("REDIS_PORT", positive("spring.data.redis.port", 65535));
            String redis = value("spring.data.redis.password");
            check("REDIS_PASSWORD", strong(redis) && !redis.equals(password) && !redis.equals(ddlPassword));
        }

        private void authentication() {
            check("JWT_SECRET", signingKey(value("jwt.secret")));
            check("JWT_EXPIRATION", positive("jwt.expiration", 3600000));
            check("AUTH_FRONTEND_URL", https(value("investment.auth.frontend-url"), ""));
            requireTrue("server.servlet.session.cookie.secure", "server.servlet.session.cookie.http-only");
            check("server.servlet.session.cookie.same-site",
                    "lax".equalsIgnoreCase(value("server.servlet.session.cookie.same-site")));
            String google = value("investment.auth.google-enabled");
            check("GOOGLE_LOGIN_ENABLED", "true".equalsIgnoreCase(google) || "false".equalsIgnoreCase(google));
            if ("true".equalsIgnoreCase(google)) {
                check("GOOGLE_CLIENT_ID", configured(value("GOOGLE_CLIENT_ID")));
                check("GOOGLE_CLIENT_SECRET", configured(value("GOOGLE_CLIENT_SECRET")));
                check("GOOGLE_REDIRECT_URI", https(value("GOOGLE_REDIRECT_URI"), "/login/oauth2/code/google"));
            }
            check("SMTP_HOST", host(value("spring.mail.host")));
            check("SMTP_PORT", positive("spring.mail.port", 65535));
            check("SMTP_USERNAME", configured(value("spring.mail.username")));
            check("SMTP_PASSWORD", configured(value("spring.mail.password")));
            check("AUTH_MAIL_FROM", value("investment.auth.mail-from").matches("[^\\s@<>]+@[^\\s@<>]+\\.[^\\s@<>]+"));
            requireTrue("spring.mail.properties.mail.smtp.auth", "spring.mail.properties.mail.smtp.starttls.enable",
                    "spring.mail.properties.mail.smtp.starttls.required", "spring.mail.properties.mail.smtp.ssl.checkserveridentity");
        }

        private void integrations() {
            check("BRAPI_TOKEN", configured(value("brapi.token")));
            endpoint("brapi.base-url", "https://brapi.dev", false);
            endpoint("bcb.base-url", "https://api.bcb.gov.br", false);
            endpoint("coingecko.base-url", "https://api.coingecko.com/api/v3", false);
            if (env.containsProperty("treasury.csv-url")) {
                check("treasury.csv-url", value("treasury.csv-url").matches(
                        "https://www\\.tesourotransparente\\.gov\\.br/[-a-zA-Z0-9_/]+\\.csv"));
            }
            endpoint("investment.market.capital-url", "https://capitalagora.com.br", true);
            endpoint("investment.market.public-list-url", "https://brapi.dev", true);
            endpoint("investment.market.hg-url", "https://api.hgbrasil.com", true);
            if (!value("investment.market.hg-url").isEmpty()) {
                check("investment.market.hg-key", configured(value("investment.market.hg-key")));
            }
            String key = value("coingecko.api-key");
            check("coingecko.api-key", key.isEmpty() || configured(key));
        }

        private void endpoint(String key, String allowed, boolean optional) {
            if (!env.containsProperty(key)) return; // client's built-in official URL
            String url = value(key);
            check(key, allowed.equals(url) || (optional && url.isEmpty()));
        }

        private void requireTrue(String... keys) {
            for (String key : keys) check(key, "true".equalsIgnoreCase(value(key)));
        }

        private void check(String name, boolean valid) {
            if (!valid) errors.add(name);
        }

        private String value(String name) {
            try {
                return env.getProperty(name, "");
            } catch (IllegalArgumentException ex) {
                errors.add(name);
                return "";
            }
        }

        private boolean positive(String name, int max) {
            try {
                int n = Integer.parseInt(value(name));
                return n > 0 && n <= max;
            } catch (NumberFormatException ex) {
                return false;
            }
        }
    }

    private static boolean role(String name) {
        return name.matches("[a-z_][a-z0-9_]{0,62}") && !Set.of("postgres", "root", "admin", "test").contains(name);
    }

    private static boolean configured(String text) {
        return !text.isBlank() && text.equals(text.strip()) && !text.contains("${")
                && !text.matches("(?is).*(change[-_ ]?me|placeholder|replace[-_ ]?me|your[-_]|troque[-_]|[\\r\\n]).*")
                && !text.matches("(?i)<.*>|test|secret|password|dummy|token|undefined|null|synthetic-test-only");
    }

    private static boolean strong(String password) {
        return configured(password) && password.length() >= 16 && password.chars().distinct().count() >= 8;
    }

    private static boolean signingKey(String encoded) {
        try {
            byte[] key = Base64.getDecoder().decode(encoded);
            return key.length >= 32 && IntStream.range(0, key.length).map(i -> key[i]).distinct().count() >= 16
                    && !Arrays.equals(key, 0, key.length / 2, key, key.length / 2, key.length);
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }

    private static boolean host(String host) {
        return host != null && host.matches("[a-zA-Z0-9][-a-zA-Z0-9.]*[a-zA-Z0-9]")
                && !host.matches("(?i)(.*\\.)?localhost|(?:127|0)\\..*");
    }

    private static boolean postgres(String url) {
        if (!url.startsWith("jdbc:postgresql://")) return false;
        try {
            URI uri = URI.create(url.substring(5));
            return host(uri.getHost()) && uri.getUserInfo() == null && uri.getFragment() == null
                    && uri.getPort() != 0 && uri.getPort() <= 65535 && uri.getRawPath().matches("/[a-zA-Z0-9_-]+")
                    && (uri.getRawQuery() == null || "sslmode=verify-full".equals(uri.getRawQuery()));
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }

    private static boolean https(String url, String path) {
        try {
            URI uri = URI.create(url);
            return "https".equals(uri.getScheme()) && host(uri.getHost()) && uri.getHost().contains(".")
                    && uri.getPort() != 0 && uri.getPort() <= 65535 && uri.getUserInfo() == null
                    && uri.getRawQuery() == null && uri.getFragment() == null
                    && (path.equals(uri.getRawPath()) || (path.isEmpty() && "/".equals(uri.getRawPath())));
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }
}
