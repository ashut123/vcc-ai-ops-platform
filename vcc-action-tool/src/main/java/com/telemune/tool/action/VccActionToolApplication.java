package com.telemune.tool.action;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.Environment;

@SpringBootApplication
public class VccActionToolApplication {

    private static final Logger logger = LoggerFactory.getLogger(VccActionToolApplication.class);

    public static void main(String[] args) {
        ConfigurableApplicationContext ctx = SpringApplication.run(VccActionToolApplication.class, args);
        logStartup(ctx.getEnvironment());
    }

    private static void logStartup(Environment env) {
        logger.info("================ vcc-action-tool READY ================");
        logger.info("  server.port     : {}", env.getProperty("server.port"));
        logger.info("  datasource.url  : {}", env.getProperty("spring.datasource.url"));
        logger.info("  datasource.user : {}", env.getProperty("spring.datasource.username"));
        logger.info("  log dir         : {}", resolveLogDir());
        logger.warn("  THIS SERVICE PERFORMS MUTATING WRITES (subscriber STATUS / RATE_PLAN).");
        logger.warn("  It is PAUSED pending the Phase 7 guardrail checklist. Every action is "
                  + "logged at INFO with a MASKED MSISDN; see the -error.log for failures.");
        logger.info("======================================================");
    }

    static String resolveLogDir() {
        String d = System.getProperty("VCC_LOG_DIR");
        if (d == null) d = System.getenv("VCC_LOG_DIR");
        return (d != null) ? d : "/home/Ashutosh/logs (default)";
    }
}
