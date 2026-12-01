package com.telemune.tool.action.config;

import com.telemune.tool.action.tools.VccActionTools;
import io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import io.modelcontextprotocol.server.transport.HttpServletSseServerTransportProvider;
import io.modelcontextprotocol.spec.McpServerTransportProvider;
import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import org.springframework.boot.web.servlet.ServletRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.json.JsonMapper;

@Configuration
public class McpConfig {

    private static final Logger logger = LoggerFactory.getLogger(McpConfig.class);

    @Bean
    public ToolCallbackProvider vccActionToolCallbackProvider(VccActionTools actionTools) {
        ToolCallbackProvider provider = MethodToolCallbackProvider.builder()
                .toolObjects(actionTools)
                .build();
        logger.info("[MCP] registered {} @Tool method(s) from {}",
                provider.getToolCallbacks().length, actionTools.getClass().getSimpleName());
        for (var cb : provider.getToolCallbacks()) {
            logger.debug("[MCP]   tool: {}", cb.getToolDefinition().name());
        }
        return provider;
    }

    @Bean
    public McpServerTransportProvider mcpServerTransportProvider() {
        logger.info("[MCP] SSE transport baseUrl=http://localhost:8093 sse=/sse message=/mcp/message");
        return HttpServletSseServerTransportProvider.builder()
                .jsonMapper(new JacksonMcpJsonMapper(JsonMapper.shared()))
                .baseUrl("http://localhost:8093")
                .sseEndpoint("/sse")
                .messageEndpoint("/mcp/message")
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
        logger.info("[MCP] registered servlet 'mcpSseServlet' on /sse and /mcp/message (async=true)");
        return bean;
    }
}
