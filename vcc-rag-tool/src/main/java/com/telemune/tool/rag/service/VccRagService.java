package com.telemune.tool.rag.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.reader.pdf.PagePdfDocumentReader;
import com.telemune.tool.rag.splitter.HeadingAwareTextSplitter;
import com.telemune.tool.rag.splitter.MarkdownSectionSplitter;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.FileSystemResource;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import jakarta.annotation.PostConstruct;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

@Service
public class VccRagService {

    private static final Logger logger = LoggerFactory.getLogger(VccRagService.class);

    private final VectorStore vectorStore;
    private final EmbeddingModel embeddingModel;

    @Value("${vcc.rag.docs-path}")
    private String docsPath;

    @Value("${spring.ai.openai.embedding.options.model}")
    private String embeddingModelName;

    public VccRagService(VectorStore vectorStore, EmbeddingModel embeddingModel) {
        this.vectorStore = vectorStore;
        this.embeddingModel = embeddingModel;
    }

    /**
     * Calls the real embedding endpoint from inside this running service — proves
     * reachability and that the configured model actually works, using the exact same
     * client the ingestion path uses. Does not touch the vector store.
     * (2026-08-26: provider-agnostic name kept on purpose — this is the second embedding
     * provider this service has used, Ollama then OpenAI; naming it after whichever is
     * current just means renaming it again next time.)
     */
    public Map<String, Object> checkEmbeddingReachability() {
        Map<String, Object> result = new LinkedHashMap<>();
        try {
            float[] vector = embeddingModel.embed("connectivity check");
            result.put("reachable", true);
            result.put("model", embeddingModelName);
            result.put("dimensions", vector.length);
        } catch (Exception e) {
            result.put("reachable", false);
            result.put("model", embeddingModelName);
            result.put("error", e.getMessage());
        }
        return result;
    }

    @PostConstruct
    public void loadExistingDocs() {
        File docsDir = new File(docsPath);
        if (!docsDir.exists()) {
            docsDir.mkdirs();
            logger.info("Created VCC docs directory: {}", docsPath);
            return;
        }
        File[] docs = docsDir.listFiles((d, name) -> {
            String lower = name.toLowerCase();
            return lower.endsWith(".pdf") || lower.endsWith(".md");
        });
        if (docs == null || docs.length == 0) {
            logger.info("No existing documents found in {}. Upload via /rag/upload", docsPath);
            return;
        }
        for (File doc : docs) {
            try {
                if (doc.getName().toLowerCase().endsWith(".md")) {
                    ingestMarkdown(doc);
                } else {
                    ingestPdf(new FileSystemResource(doc), doc.getName());
                }
                logger.info("Loaded existing document: {}", doc.getName());
            } catch (Exception e) {
                logger.error("Failed to load document {}: {}", doc.getName(), e.getMessage());
            }
        }
    }

    public String uploadAndIngest(MultipartFile file) throws IOException {
        if (!file.getOriginalFilename().toLowerCase().endsWith(".pdf")) {
            return "Only PDF files are supported.";
        }
        Path savePath = Paths.get(docsPath, file.getOriginalFilename());
        Files.createDirectories(savePath.getParent());
        file.transferTo(savePath.toFile());
        ingestPdf(new FileSystemResource(savePath.toFile()), file.getOriginalFilename());
        return "PDF '" + file.getOriginalFilename() + "' uploaded and indexed successfully.";
    }

    private void ingestPdf(FileSystemResource resource, String fileName) {
        logger.info("Ingesting PDF: {}", fileName);
        PagePdfDocumentReader reader = new PagePdfDocumentReader(resource);
        List<Document> pages = reader.get();
        // Heading-aware split (one chunk per §X / §X.Y section) instead of a fixed token
        // count, so a call flow or procedure never gets cut mid-flow. See
        // HeadingAwareTextSplitter's class doc for how headings are detected in this
        // (unstructured, no-outline) PDF.
        HeadingAwareTextSplitter splitter = new HeadingAwareTextSplitter();
        List<Document> chunks = splitter.split(pages, fileName);
        vectorStore.add(chunks);
        logger.info("Ingested {} chunks from PDF: {}", chunks.size(), fileName);
    }

    private void ingestMarkdown(File file) throws IOException {
        logger.info("Ingesting Markdown: {}", file.getName());
        String markdown = Files.readString(file.toPath());
        MarkdownSectionSplitter splitter = new MarkdownSectionSplitter();
        List<Document> chunks = splitter.split(markdown, file.getName());
        vectorStore.add(chunks);
        logger.info("Ingested {} chunks from Markdown: {}", chunks.size(), file.getName());
    }

    public String search(String query, int topK) {
        logger.info("RAG search: {}", query);
        List<Document> results = vectorStore.similaritySearch(
            SearchRequest.builder().query(query).topK(topK).build()
        );
        if (results.isEmpty()) {
            return "DOCUMENT SEARCH RESULT: No relevant information found in the uploaded VCC documents for query: \"" + query + "\". Please upload the relevant PDF document first.";
        }
        StringBuilder sb = new StringBuilder();
        sb.append("DOCUMENT SEARCH RESULT for query: \"").append(query).append("\"\n");
        sb.append("Found ").append(results.size()).append(" relevant section(s) from uploaded documents:\n\n");
        for (int i = 0; i < results.size(); i++) {
            Document doc = results.get(i);
            String source = (String) doc.getMetadata().getOrDefault("source", "unknown");
            sb.append("--- Section ").append(i + 1).append(" (from: ").append(source).append(") ---\n");
            sb.append(doc.getText().trim()).append("\n\n");
        }
        sb.append("--- End of document sections ---\n");
        sb.append("Using the above sections, provide a clear and accurate answer to the user's question.");
        return sb.toString();
    }

    public String listDocuments() {
        File docsDir = new File(docsPath);
        File[] docs = docsDir.listFiles((d, name) -> {
            String lower = name.toLowerCase();
            return lower.endsWith(".pdf") || lower.endsWith(".md");
        });
        if (docs == null || docs.length == 0) {
            return "No documents uploaded yet. Use POST /rag/upload to add documents.";
        }
        StringBuilder sb = new StringBuilder("Uploaded VCC Documents:\n\n");
        for (File doc : docs) {
            sb.append("  - ").append(doc.getName())
              .append(" (").append(doc.length() / 1024).append(" KB)\n");
        }
        return sb.toString();
    }
}
