package com.telemune.tool.rag.controller;

import com.telemune.tool.rag.service.VccRagService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.bind.annotation.CrossOrigin;

import java.util.Map;

@CrossOrigin(origins = "*")
@RestController
@RequestMapping("/rag")
public class PdfIngestionController {

    private static final Logger logger = LoggerFactory.getLogger(PdfIngestionController.class);

    private final VccRagService ragService;

    public PdfIngestionController(VccRagService ragService) {
        this.ragService = ragService;
    }

    @PostMapping("/upload")
    public ResponseEntity<Map<String, String>> upload(@RequestParam("file") MultipartFile file) {
        logger.info("PDF upload request: {}", file.getOriginalFilename());
        try {
            String result = ragService.uploadAndIngest(file);
            return ResponseEntity.ok(Map.of("status", "success", "message", result));
        } catch (Exception e) {
            logger.error("Upload failed: {}", e.getMessage());
            return ResponseEntity.internalServerError()
                .body(Map.of("status", "error", "message", e.getMessage()));
        }
    }

    @GetMapping("/documents")
    public ResponseEntity<Map<String, String>> listDocuments() {
        return ResponseEntity.ok(Map.of("documents", ragService.listDocuments()));
    }

    @GetMapping("/search")
    public ResponseEntity<Map<String, String>> search(@RequestParam String q) {
        return ResponseEntity.ok(Map.of("query", q, "result", ragService.search(q, 3)));
    }

    @GetMapping("/health")
    public ResponseEntity<Map<String, String>> health() {
        return ResponseEntity.ok(Map.of("status", "UP", "service", "VCC RAG Tool"));
    }

    // 2026-08-26: was /ollama-health — renamed provider-agnostic since this is the second
    // embedding provider this service has used (Ollama, now OpenAI).
    @GetMapping("/embedding-health")
    public ResponseEntity<Map<String, Object>> embeddingHealth() {
        Map<String, Object> result = ragService.checkEmbeddingReachability();
        boolean reachable = Boolean.TRUE.equals(result.get("reachable"));
        return reachable ? ResponseEntity.ok(result) : ResponseEntity.internalServerError().body(result);
    }
}
