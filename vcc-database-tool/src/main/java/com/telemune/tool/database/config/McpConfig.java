package com.telemune.tool.database.config;

import com.telemune.tool.database.tools.DbaTools;
import com.telemune.tool.database.tools.VccDatabaseTools;
import io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import io.modelcontextprotocol.server.transport.HttpServletSseServerTransportProvider;
import io.modelcontextprotocol.spec.McpServerTransportProvider;
import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.servlet.ServletRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.json.JsonMapper;

@Configuration
public class McpConfig {

    private static final Logger logger = LoggerFactory.getLogger(McpConfig.class);

    // 2026-08-28: was a hardcoded "http://localhost:8091" — found the hard way when running
    // a second instance on a different port (--server.port=8096) for a multi-site data-
    // divergence demo: the SSE transport kept advertising the OLD port as its base URL, so
    // the aggregator rejected it with "Absolute endpoint URL does not match the base URL."
    // Deriving from the actual configured port makes this service portable to any port —
    // needed for any real site whose tool-server doesn't happen to run on 8091.
    @Value("${server.port:8091}")
    private String serverPort;

    // 2026-09-18: was "http://localhost:" + serverPort — MCP's SSE protocol has the server
    // tell each client "send your next messages back to this exact URL" (the "endpoint"
    // event). A client comparing that against a different host it actually connected through
    // (e.g. a relay/proxy) rejects it with "Absolute endpoint URL does not match the base
    // URL." No default here on purpose — a silent "localhost" fallback is exactly what caused
    // this bug. Every deployment (local dev included) must set vcc.mcp.public-base-url
    // explicitly; startup fails loudly if it's missing instead of quietly advertising the
    // wrong host.
    @Value("${vcc.mcp.public-base-url}")
    private String publicBaseUrl;

    private static final String SSE_ENDPOINT = "/sse";
    private static final String MESSAGE_ENDPOINT = "/mcp/message";

    @Bean
    public ToolCallbackProvider vccDatabaseToolCallbackProvider(VccDatabaseTools dbTools,
                                                                DbaTools dbaTools) {
        ToolCallbackProvider provider = MethodToolCallbackProvider.builder()
                .toolObjects(dbTools, dbaTools)
                .build();
        // Tool count is the single most useful startup fact for this service: if the
        // aggregator reports fewer tools than expected, this line says whether they were
        // ever registered here in the first place.
        int count = provider.getToolCallbacks().length;
        logger.info("[MCP] registered {} @Tool method(s) from {}", count,
                dbTools.getClass().getSimpleName());
        for (var cb : provider.getToolCallbacks()) {
            logger.debug("[MCP]   tool: {}", cb.getToolDefinition().name());
        }
        return provider;
    }

    @Bean
    public McpServerTransportProvider mcpServerTransportProvider() {
        logger.info("[MCP] SSE transport baseUrl={} sse={} message={}",
                publicBaseUrl, SSE_ENDPOINT, MESSAGE_ENDPOINT);
        return HttpServletSseServerTransportProvider.builder()
                .jsonMapper(new JacksonMcpJsonMapper(JsonMapper.shared()))
                .baseUrl(publicBaseUrl)
                .sseEndpoint(SSE_ENDPOINT)
                .messageEndpoint(MESSAGE_ENDPOINT)
                .build();
    }

    @Bean
    public ServletRegistrationBean<HttpServletSseServerTransportProvider> mcpServletRegistration(
            McpServerTransportProvider mcpServerTransportProvider) {
        HttpServletSseServerTransportProvider servlet =
                (HttpServletSseServerTransportProvider) mcpServerTransportProvider;
        ServletRegistrationBean<HttpServletSseServerTransportProvider> bean =
                new ServletRegistrationBean<>(servlet, "/sse", "/mcp/message");
        bean.setName("mcpSseServlet");
        bean.setAsyncSupported(true);
        return bean;
    }
}
