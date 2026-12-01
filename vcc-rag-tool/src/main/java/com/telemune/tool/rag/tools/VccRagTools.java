package com.telemune.tool.rag.tools;

import com.telemune.tool.rag.service.VccRagService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.stereotype.Component;

@Component
public class VccRagTools {

    private static final Logger logger = LoggerFactory.getLogger(VccRagTools.class);

    private final VccRagService ragService;

    public VccRagTools(VccRagService ragService) {
        this.ragService = ragService;
    }

    @Tool(description = "Search VCC PDF documents and knowledge base for information about VCC policies, service details, documentation, technical guides. Use when user asks about VCC documentation, policies, how things work, or any question that needs document knowledge.")
    public String searchVccDocuments(String query) {
        logger.info("[RAG Tool] searchVccDocuments: {}", query);
        return ragService.search(query, 4);
    }

    @Tool(description = "Get specific VCC policy or guideline information from uploaded documents. Use when user asks about a specific VCC policy, rule, or guideline topic.")
    public String getVccPolicyInfo(String topic) {
        logger.info("[RAG Tool] getVccPolicyInfo: {}", topic);
        return ragService.search("VCC policy " + topic, 5);
    }

    @Tool(description = "List all VCC PDF documents that have been uploaded and indexed in the knowledge base.")
    public String listVccDocuments() {
        logger.info("[RAG Tool] listVccDocuments called");
        return ragService.listDocuments();
    }
}
