package com.telemune.tool.database.dba;

import com.telemune.tool.database.dba.DbaModels.MetricsPayload;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * The real, unmodified {@code DbaLocalAgent.java} hardcodes its metrics POST to
 * {@code <central.url>/api/v1/metrics} (confirmed by reading its
 * {@code MetricsPublisher.publish()}) — it cannot be changed to hit {@code /api/dba/metrics}
 * instead (frozen per the spec's own table, "stays Java 8", does not move). This is a
 * path-only alias so the real agent can point {@code central.url} straight at this service
 * with zero agent-side changes, while the "real" endpoint stays under {@code /api/dba} for
 * everything else this port owns (no class-level {@code @RequestMapping} here on purpose —
 * Spring always concatenates a controller's class-level prefix onto its methods, so the only
 * way to expose a path OUTSIDE {@code /api/dba} is a separate controller like this one).
 */
@RestController
public class DbaLegacyMetricsController {

    private final DbaIngestController ingestController;

    public DbaLegacyMetricsController(DbaIngestController ingestController) {
        this.ingestController = ingestController;
    }

    @PostMapping("/api/v1/metrics")
    public Map<String, Object> legacyIngest(@RequestBody MetricsPayload payload) {
        return ingestController.ingestMetrics(payload);
    }
}
