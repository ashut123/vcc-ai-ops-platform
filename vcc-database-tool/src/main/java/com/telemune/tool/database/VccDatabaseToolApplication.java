package com.telemune.tool.database;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.Environment;
import org.springframework.scheduling.annotation.EnableScheduling;

// EnableScheduling added 2026-11-25 for DbaScheduledExecutor (deferred/scheduled pending-action
// execution — e.g. a big cleanup deferred to 3 AM), the first @Scheduled consumer in this service.
@EnableScheduling
@SpringBootApplication
public class VccDatabaseToolApplication {

    private static final Logger logger = LoggerFactory.getLogger(VccDatabaseToolApplication.class);

    public static void main(String[] args) {
        ConfigurableApplicationContext ctx = SpringApplication.run(VccDatabaseToolApplication.class, args);
        logStartup(ctx.getEnvironment());
    }

    /** Startup banner in the log file, so a log read alone tells you how the service was
     *  configured. Never logs the datasource password. */
    private static void logStartup(Environment env) {
        logger.info("================ vcc-database-tool READY ================");
        logger.info("  server.port     : {}", env.getProperty("server.port"));
        logger.info("  datasource.url  : {}", env.getProperty("spring.datasource.url"));
        logger.info("  datasource.user : {}", env.getProperty("spring.datasource.username"));
        logger.info("  mcp.server.name : {}", env.getProperty("spring.ai.mcp.server.name"));
        logger.info("  mcp.protocol    : {}", env.getProperty("spring.ai.mcp.server.protocol"));
        logger.info("  log dir         : {}", resolveLogDir());
        logger.info("=========================================================");
    }

    static String resolveLogDir() {
        String d = System.getProperty("VCC_LOG_DIR");
        if (d == null) d = System.getenv("VCC_LOG_DIR");
        return (d != null) ? d : "/home/Ashutosh/logs (default)";
    }
}
