package com.telemune.mcp.client.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * Allows the React dev server (a different origin/port from this backend) to call
 * /agent/**, /api/**, and /rag/** directly during local development.
 */
@Configuration
public class CorsConfig {

    private static final Logger logger = LoggerFactory.getLogger(CorsConfig.class);

    private static final String[] ALLOWED_ORIGINS =
            {"http://localhost:5173", "http://192.168.1.91:5173",
             "http://localhost:8080", "http://192.168.1.91:8080"};

    @Bean
    public WebMvcConfigurer corsConfigurer() {
        // Logged because a browser CORS rejection looks identical to a backend outage from
        // the UI side. Note the portal normally runs on 8080 behind the Vite proxy (same
        // origin, no CORS), so these origins only matter if the UI is served on 5173.
        logger.info("[CORS] allowed origins {} for /agent/**, /api/**, /rag/**",
                String.join(", ", ALLOWED_ORIGINS));
        return new WebMvcConfigurer() {
            @Override
            public void addCorsMappings(CorsRegistry registry) {
                registry.addMapping("/agent/**")
                        .allowedOrigins(ALLOWED_ORIGINS)
                        .allowedMethods("GET", "POST");
                registry.addMapping("/api/**")
                        .allowedOrigins(ALLOWED_ORIGINS)
                        // Was GET-only - broken for POST /api/alerts/threshold (2026-11-26):
                        // the Vite dev proxy's changeOrigin rewrites Host to 8083 while leaving
                        // Origin as localhost:8080, so Spring sees them mismatch and enforces
                        // CORS even though the browser itself considers this same-origin.
                        .allowedMethods("GET", "POST");
                registry.addMapping("/rag/**")
                        .allowedOrigins(ALLOWED_ORIGINS)
                        .allowedMethods("GET", "POST");
            }
        };
    }
}
