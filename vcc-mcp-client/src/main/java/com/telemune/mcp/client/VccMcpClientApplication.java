package com.telemune.mcp.client;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.Environment;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
public class VccMcpClientApplication {

    private static final Logger logger = LoggerFactory.getLogger(VccMcpClientApplication.class);

    public static void main(String[] args) {
        ConfigurableApplicationContext ctx = SpringApplication.run(VccMcpClientApplication.class, args);
        logStartup(ctx.getEnvironment());
    }

    /** Startup banner. Deliberately logs the LLM model and base-url (a deprecated model
     *  is a common outage cause) but never the API key or datasource password. */
    private static void logStartup(Environment env) {
        logger.info("================ vcc-mcp-client (agent) READY ================");
        logger.info("  server.port     : {}", env.getProperty("server.port"));
        logger.info("  llm.base-url    : {}", env.getProperty("spring.ai.openai.base-url"));
        logger.info("  llm.model       : {}", env.getProperty("spring.ai.openai.chat.options.model"));
        logger.info("  llm.api-key     : {}", mask(env.getProperty("spring.ai.openai.api-key")));
        logger.info("  mcp.aggregator  : {}",
                env.getProperty("spring.ai.mcp.client.sse.connections.vcc-mcp-aggregator.url"));
        logger.info("  datasource.url  : {}", env.getProperty("spring.datasource.url"));
        logger.info("  datasource.user : {}", env.getProperty("spring.datasource.username"));
        logger.info("  vcc.logs.dir    : {}", env.getProperty("vcc.logs.dir"));
        logger.info("  log dir         : {}", resolveLogDir());
        logger.info("==============================================================");
    }

    /** Shows only enough of a secret to confirm which key is loaded. */
    private static String mask(String secret) {
        if (secret == null || secret.isBlank()) return "(not set)";
        if (secret.length() <= 8) return "****";
        return secret.substring(0, 6) + "…****(len=" + secret.length() + ")";
    }

    static String resolveLogDir() {
        String d = System.getProperty("VCC_LOG_DIR");
        if (d == null) d = System.getenv("VCC_LOG_DIR");
        return (d != null) ? d : "/home/Ashutosh/logs (default)";
    }
}
