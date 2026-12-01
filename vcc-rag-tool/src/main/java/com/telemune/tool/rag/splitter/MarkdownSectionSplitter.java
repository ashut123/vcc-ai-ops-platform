package com.telemune.tool.rag.splitter;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Splits a Markdown document into one chunk per heading, using real {@code #}/{@code ##}/
 * {@code ###} markers — no heuristics needed here, unlike {@link HeadingAwareTextSplitter}'s
 * PDF regex approach, because Markdown headings are unambiguous syntax, not font-size guesses
 * recovered from extracted text.
 *
 * <p>Section numbers are read directly from the heading text where the document already
 * numbers itself (e.g. {@code "## 4. Services Offered"} -> number {@code "4"},
 * {@code "### 4.1 Voicemail (VM) and Voicenote (VN)"} -> number {@code "4.1"}). The lone H1
 * document title carries no number and is kept as a preamble-style section.
 *
 * <p>A chunk's body is everything between its heading and the next heading of ANY level —
 * so a top-level section's own body is just its lead-in prose before its first subsection,
 * matching how {@link HeadingAwareTextSplitter} treats the PDF's H1/H2 split.
 */
public class MarkdownSectionSplitter {

    private static final Logger logger = LoggerFactory.getLogger(MarkdownSectionSplitter.class);

    /** "#" through "######" followed by a space, then the heading text. */
    private static final Pattern HEADING = Pattern.compile("^(#{1,6})\\s+(.+?)\\s*$");
    /** Pulls a leading "4", "4.1", "4.2.1" off the heading text, if present. */
    private static final Pattern NUMBER_PREFIX = Pattern.compile("^(\\d+(?:\\.\\d+)*)\\.?\\s+(.+)$");

    public record Section(String number, String heading, int level, StringBuilder body) {}

    public List<Document> split(String markdown, String source) {
        List<Section> sections = detectSections(markdown);
        List<Document> chunks = new ArrayList<>();
        for (Section s : sections) {
            String body = s.body().toString().trim();
            if (body.isEmpty()) continue;
            String label = s.number().isEmpty() ? s.heading() : "Section " + s.number() + " " + s.heading();
            String content = label.isEmpty() ? body : label + "\n\n" + body;
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("source", source);
            meta.put("section", s.number());
            meta.put("heading", s.heading());
            meta.put("level", s.level());
            chunks.add(new Document(content, meta));
        }
        logger.info("[RAG] MarkdownSectionSplitter produced {} chunk(s) from {}", chunks.size(), source);
        return chunks;
    }

    public List<Section> detectSections(String markdown) {
        List<Section> sections = new ArrayList<>();
        Section current = new Section("", "", 0, new StringBuilder());
        sections.add(current);

        for (String rawLine : markdown.split("\n", -1)) {
            Matcher h = HEADING.matcher(rawLine);
            if (h.matches()) {
                int level = h.group(1).length();
                String text = h.group(2).trim();
                Matcher num = NUMBER_PREFIX.matcher(text);
                String number = num.matches() ? num.group(1) : "";
                String title = num.matches() ? num.group(2).trim() : text;
                current = new Section(number, title, level, new StringBuilder());
                sections.add(current);
            } else {
                current.body().append(rawLine).append('\n');
            }
        }
        return sections;
    }
}
