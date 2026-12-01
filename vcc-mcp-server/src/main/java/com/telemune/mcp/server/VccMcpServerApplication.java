package com.telemune.mcp.server;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.mcp.client.common.autoconfigure.McpClientAutoConfiguration;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.Environment;

import org.springframework.scheduling.annotation.EnableScheduling;

// 2026-09-23: excludes Spring AI's own McpClientAutoConfiguration, whose autoconfigured
// `mcpSyncClients` bean fails ALL site connections outright the moment one site's
// initialize() throws or times out — confirmed live to crash this whole aggregator (and
// every working site with it) whenever one flaky site's network path misbehaves.
// ResilientMcpClientConfig defines its own `mcpSyncClients` bean that connects to each site
// independently and skips failures instead of crashing; excluding the autoconfig here avoids
// a duplicate-bean-name startup error (Spring Boot 4 disables bean overriding by default).
@SpringBootApplication(exclude = McpClientAutoConfiguration.class)
@EnableScheduling // Phase 2 Batch 3: needed for McpConnectionHealthService's poll timer
public class VccMcpServerApplication {

    private static final Logger logger = LoggerFactory.getLogger(VccMcpServerApplication.class);

    public static void main(String[] args) {
        ConfigurableApplicationContext ctx = SpringApplication.run(VccMcpServerApplication.class, args);
        logStartup(ctx.getEnvironment());
    }

    /** Logs which downstream tool-servers this aggregator is federating. An unreachable
     *  SSE connection here fails MCP init after 20s and prevents startup entirely, so
     *  having the configured list in the log file is the fastest way to diagnose that. */
    private static void logStartup(Environment env) {
        logger.info("================ vcc-mcp-server (aggregator) READY ================");
        logger.info("  server.port     : {}", env.getProperty("server.port"));
        logger.info("  mcp.server.name : {}", env.getProperty("spring.ai.mcp.server.name"));
        for (String name : new String[]{"vcc-database-tool", "vcc-rag-tool", "vcc-action-tool"}) {
            String url = env.getProperty("spring.ai.mcp.client.sse.connections." + name + ".url");
            logger.info("  federating      : {} -> {}", name, (url != null ? url : "DISABLED (not configured)"));
        }
        logger.info("  log dir         : {}", resolveLogDir());
        logger.info("===================================================================");
    }

    static String resolveLogDir() {
        String d = System.getProperty("VCC_LOG_DIR");
        if (d == null) d = System.getenv("VCC_LOG_DIR");
        return (d != null) ? d : "/home/Ashutosh/logs (default)";
    }
}
