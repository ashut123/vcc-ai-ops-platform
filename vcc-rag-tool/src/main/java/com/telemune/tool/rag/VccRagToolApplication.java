package com.telemune.tool.rag;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.Environment;

@SpringBootApplication
public class VccRagToolApplication {

    private static final Logger logger = LoggerFactory.getLogger(VccRagToolApplication.class);

    public static void main(String[] args) {
        ConfigurableApplicationContext ctx = SpringApplication.run(VccRagToolApplication.class, args);
        logStartup(ctx.getEnvironment());
    }

    private static void logStartup(Environment env) {
        logger.info("================ vcc-rag-tool READY ================");
        logger.info("  server.port     : {}", env.getProperty("server.port"));
        // 2026-08-26: was spring.ai.ollama.base-url — moved to OpenAI for embeddings. Reading
        // the old key here would have silently logged "null" forever instead of the real value.
        logger.info("  embedding.base-url : {}", env.getProperty("spring.ai.openai.base-url"));
        logger.info("  mcp.server.name : {}", env.getProperty("spring.ai.mcp.server.name"));
        logger.info("  log dir         : {}", resolveLogDir());
        logger.info("  NOTE: this service needs the embedding provider above reachable; if "
                  + "the base-url is unreachable, ingestion and search will fail.");
        logger.info("===================================================");
    }

    static String resolveLogDir() {
        String d = System.getProperty("VCC_LOG_DIR");
        if (d == null) d = System.getenv("VCC_LOG_DIR");
        return (d != null) ? d : "/home/Ashutosh/logs (default)";
    }
}
