package com.telemune.tool.database.dba;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.net.http.HttpClient;
import java.time.Duration;

/**
 * READ-ONLY client for the AI-DBA central brain (the Python service in DBAgent/central).
 *
 * The brain owns every decision about remediation: its rules engine, authority gate and
 * guardrails live there. This class can only read state. It deliberately has no method that
 * posts an action or an approval; adding one requires an authenticated caller first.
 */
@Component
public class DbaBrainClient {

    private final RestClient http;

    public DbaBrainClient(@Value("${dba.brain.url:http://127.0.0.1:8085}") String baseUrl,
                          @Value("${dba.brain.timeout-ms:15000}") long timeoutMs) {
        // A hung brain must not pin a Tomcat thread: bound both connect and read.
        HttpClient jdk = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(jdk);
        factory.setReadTimeout(Duration.ofMillis(timeoutMs));
        this.http = RestClient.builder().baseUrl(baseUrl).requestFactory(factory).build();
    }

    /** Raw JSON of GET /api/v1/state. */
    public String getState() {
        return http.get().uri("/api/v1/state").retrieve().body(String.class);
    }
}
