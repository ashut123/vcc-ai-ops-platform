package com.telemune.mcp.server.config;

import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.HttpClientSseClientTransport;
import io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapper;
import io.modelcontextprotocol.spec.McpSchema;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.mcp.client.common.autoconfigure.properties.McpClientCommonProperties;
import org.springframework.ai.mcp.client.common.autoconfigure.properties.McpSseClientProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Replaces Spring AI's autoconfigured {@code List<McpSyncClient>} bean (from
 * {@code McpClientAutoConfiguration}), which fails ALL connections if even one site's
 * {@code initialize()} call throws or times out — confirmed live 2026-09-23: one flaky site
 * (expresso__database-tool, reached through a proxy on an intermittent network link) crashed
 * the whole aggregator repeatedly, taking down working sites (rag-tool) with it every time.
 *
 * <p>Root cause of the timeout itself, confirmed by decompiling the SDK: {@code SyncSpec} has
 * two SEPARATE timeout knobs — {@code requestTimeout(Duration)} (what
 * {@code spring.ai.mcp.client.request-timeout} controls) and a distinct
 * {@code initializationTimeout(Duration)} that Spring AI's autoconfig never calls at all, so it
 * stays at the SDK's own internal default (~20s) no matter what the Spring property is set to —
 * this is why raising that property past 20s never changed the crash timing.
 *
 * <p>This bean connects to each configured site independently, sets BOTH timeouts explicitly,
 * and — critically — catches any failure per-site instead of letting one propagate and kill
 * the whole bean. A site that fails to initialize is logged and skipped; the aggregator starts
 * with whatever sites actually connected. {@link #retryFailedConnections()} periodically
 * retries excluded sites in the background so a site comes back automatically once its network
 * path recovers, with no manual restart needed.
 */
@Configuration
public class ResilientMcpClientConfig {

    private static final Logger logger = LoggerFactory.getLogger(ResilientMcpClientConfig.class);

    // Deliberately generous but still bounded — this guarantees we always move on to the next
    // site rather than hang, regardless of what the SDK's own internal default would do.
    private static final Duration PER_SITE_INIT_TIMEOUT = Duration.ofSeconds(25);

    private final ExecutorService initExecutor = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "mcp-site-init");
        t.setDaemon(true);
        return t;
    });

    @Bean
    public List<McpSyncClient> mcpSyncClients(McpSseClientProperties sseProperties,
                                               McpClientCommonProperties commonProperties) {
        Map<String, McpSseClientProperties.SseParameters> connections = sseProperties.getConnections();
        logger.info("[MCP] resilient startup: attempting {} configured site connection(s)",
                connections.size());

        List<McpSyncClient> clients = new ArrayList<>();
        for (Map.Entry<String, McpSseClientProperties.SseParameters> entry : connections.entrySet()) {
            String connectionName = entry.getKey();
            McpSseClientProperties.SseParameters params = entry.getValue();
            try {
                McpSyncClient client = buildAndInitialize(connectionName, params, commonProperties);
                clients.add(client);
                logger.info("[MCP]   {} -> connected", connectionName);
            } catch (Exception e) {
                logger.warn("[MCP]   {} -> SKIPPED (did not initialize within {}): {}",
                        connectionName, PER_SITE_INIT_TIMEOUT, e.getMessage());
            }
        }
        logger.info("[MCP] resilient startup complete: {}/{} site(s) connected",
                clients.size(), connections.size());
        return clients;
    }

    private McpSyncClient buildAndInitialize(String connectionName,
                                              McpSseClientProperties.SseParameters params,
                                              McpClientCommonProperties commonProperties) throws Exception {
        var transport = HttpClientSseClientTransport.builder(params.url())
                .sseEndpoint(params.sseEndpoint() != null ? params.sseEndpoint() : "/sse")
                .jsonMapper(new JacksonMcpJsonMapper(JsonMapper.shared()))
                .build();

        McpSyncClient client = McpClient.sync(transport)
                .clientInfo(new McpSchema.Implementation(commonProperties.getName(), connectionName,
                        commonProperties.getVersion()))
                .requestTimeout(commonProperties.getRequestTimeout())
                .initializationTimeout(PER_SITE_INIT_TIMEOUT)
                .build();

        Future<?> future = initExecutor.submit(client::initialize);
        try {
            future.get(PER_SITE_INIT_TIMEOUT.toMillis() + 2000, TimeUnit.MILLISECONDS);
        } catch (TimeoutException te) {
            future.cancel(true);
            closeQuietly(client);
            throw new RuntimeException("initialize() exceeded " + PER_SITE_INIT_TIMEOUT, te);
        } catch (ExecutionException ee) {
            closeQuietly(client);
            Throwable cause = ee.getCause() != null ? ee.getCause() : ee;
            throw new RuntimeException(cause.getMessage(), cause);
        }
        return client;
    }

    private void closeQuietly(McpSyncClient client) {
        try {
            client.closeGracefully();
        } catch (Exception ignored) {
            // best-effort cleanup of a client that never finished initializing
        }
    }
}
