package org.lucoenergia.conluz.infrastructure.shared.security;

import org.junit.jupiter.api.Test;
import org.springframework.web.cors.CorsConfiguration;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The web client and the API live on different names of the same domain in a real deployment, so the browser
 * needs CORS to accept the web client's origin — and only that one.
 */
class CorsConfigurationTest {

    @Test
    void acceptsExactlyTheConfiguredOrigin() {
        CorsConfiguration configuration = WebSecurityConfig.corsConfiguration(List.of("https://app.example.com"));

        assertThat(configuration.checkOrigin("https://app.example.com")).isEqualTo("https://app.example.com");
        assertThat(configuration.checkOrigin("https://evil.example.com")).isNull();
    }

    @Test
    void acceptsEverySubdomainWhenTheEntryHasAWildcard() {
        CorsConfiguration configuration = WebSecurityConfig.corsConfiguration(List.of("https://*.example.com"));

        assertThat(configuration.checkOrigin("https://app.example.com")).isEqualTo("https://app.example.com");
        assertThat(configuration.checkOrigin("https://admin.example.com")).isEqualTo("https://admin.example.com");
        assertThat(configuration.checkOrigin("https://evil.example.com")).isEqualTo("https://evil.example.com");
        assertThat(configuration.checkOrigin("https://example.com.evil.test")).isNull();
        assertThat(configuration.checkOrigin("http://app.example.com")).isNull();
    }

    @Test
    void aPortRangeCoversTheLocalDevelopmentPorts() {
        CorsConfiguration configuration = WebSecurityConfig.corsConfiguration(List.of("http://localhost:*"));

        assertThat(configuration.checkOrigin("http://localhost:3001")).isEqualTo("http://localhost:3001");
        assertThat(configuration.checkOrigin("http://localhost:5173")).isEqualTo("http://localhost:5173");
        assertThat(configuration.checkOrigin("https://localhost:3001")).isNull();
    }

    @Test
    void ignoresBlanksAndCommasWithSpaces() {
        CorsConfiguration configuration = WebSecurityConfig.corsConfiguration(
                List.of(" https://app.example.com ", "", "  "));

        assertThat(configuration.getAllowedOrigins()).containsExactly("https://app.example.com");
        assertThat(configuration.checkOrigin("https://app.example.com")).isEqualTo("https://app.example.com");
    }

    @Test
    void credentialsTravelWithTheAllowedOrigin() {
        CorsConfiguration configuration = WebSecurityConfig.corsConfiguration(List.of("https://*.example.com"));

        assertThat(configuration.getAllowCredentials()).isTrue();
        assertThat(configuration.getAllowedMethods()).contains("POST", "OPTIONS");
        assertThat(configuration.getExposedHeaders()).containsExactly("Content-Disposition");
    }
}
