package com.telemune.mcp.client.controller;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.*;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.multipart.MultipartFile;

import java.util.Map;

/**
 * Proxies RAG/PDF calls from the browser to vcc-rag-tool:8092.
 * Browser only ever talks to localhost:8083 — no CORS needed.
 */
@RestController
@RequestMapping("/rag")
public class RagProxyController {

    private static final Logger logger = LoggerFactory.getLogger(RagProxyController.class);
    private static final String RAG_TOOL_BASE = "http://localhost:8092";

    private final RestTemplate restTemplate = new RestTemplate();

    @PostMapping("/upload")
    public ResponseEntity<Map> uploadPdf(@RequestParam("file") MultipartFile file) {
        logger.info("Proxying PDF upload to vcc-rag-tool: {}", file.getOriginalFilename());
        try {
            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.MULTIPART_FORM_DATA);

            ByteArrayResource fileResource = new ByteArrayResource(file.getBytes()) {
                @Override public String getFilename() { return file.getOriginalFilename(); }
            };

            MultiValueMap<String, Object> body = new LinkedMultiValueMap<>();
            body.add("file", new HttpEntity<>(fileResource, buildFileHeaders(file)));

            HttpEntity<MultiValueMap<String, Object>> request = new HttpEntity<>(body, headers);
            ResponseEntity<Map> response = restTemplate.postForEntity(
                RAG_TOOL_BASE + "/rag/upload", request, Map.class);

            return ResponseEntity.status(response.getStatusCode()).body(response.getBody());

        } catch (Exception e) {
            logger.error("PDF proxy upload failed: {}", e.getMessage());
            return ResponseEntity.internalServerError()
                .body(Map.of("status", "error", "message", "vcc-rag-tool unreachable: " + e.getMessage()));
        }
    }

    @GetMapping("/documents")
    public ResponseEntity<Map> listDocuments() {
        try {
            ResponseEntity<Map> response = restTemplate.getForEntity(
                RAG_TOOL_BASE + "/rag/documents", Map.class);
            return ResponseEntity.ok(response.getBody());
        } catch (Exception e) {
            logger.error("Failed to fetch documents from vcc-rag-tool: {}", e.getMessage());
            return ResponseEntity.internalServerError()
                .body(Map.of("documents", "Cannot reach vcc-rag-tool: " + e.getMessage()));
        }
    }

    @GetMapping("/health")
    public ResponseEntity<Map> health() {
        try {
            ResponseEntity<Map> response = restTemplate.getForEntity(
                RAG_TOOL_BASE + "/rag/health", Map.class);
            return ResponseEntity.ok(response.getBody());
        } catch (Exception e) {
            return ResponseEntity.internalServerError()
                .body(Map.of("status", "DOWN", "message", e.getMessage()));
        }
    }

    private HttpHeaders buildFileHeaders(MultipartFile file) {
        HttpHeaders fh = new HttpHeaders();
        fh.setContentType(MediaType.APPLICATION_OCTET_STREAM);
        fh.setContentDispositionFormData("file", file.getOriginalFilename());
        return fh;
    }
}
