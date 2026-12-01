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
 * Splits a PDF's extracted pages into one chunk per section/heading (e.g. "4.1 Media VM
 * Processes"), instead of Spring AI's default {@code TokenTextSplitter}, which cuts at a
 * fixed token count with no regard for document structure — the exact thing this replaces.
 *
 * <p><b>Why not {@code TextSplitter}/{@code ParagraphPdfDocumentReader}.</b> Spring AI's
 * {@code TextSplitter} base class only lets a subclass return plain strings
 * ({@code splitText(String) -> List<String>}); metadata is copied verbatim from the source
 * page to every resulting chunk, with no hook to attach a distinct section number and
 * heading per chunk. {@code ParagraphPdfDocumentReader} relies on the PDF's embedded
 * bookmark/outline catalog — checked with {@code pdfinfo} against the actual VCC doc
 * ("Tagged: no", no outline) — so there is nothing for it to split on here. This class is
 * therefore a standalone splitter, not an extension of either.
 *
 * <h3>Heading detection, from the actual extracted text — not assumed</h3>
 * The source PDF has no real structure; "headings" are just large-font lines that happen to
 * start with a number. Extracted text (via {@code PagePdfDocumentReader}, which preserves one
 * line per visual PDF line) shows two numbering levels:
 * <pre>
 *   H1: "4.        VCC          MODULES ..."        -> section "4",   ALL-CAPS remainder
 *   H2: "4.1        Media    VM   Processes ..."    -> section "4.1", Title-Case remainder
 * </pre>
 * Both carry irregular multi-space padding from the PDF's layout-preserving text stripper
 * (visual column alignment, not real word breaks) — every line is whitespace-normalized
 * (runs of spaces collapsed to one) before matching.
 *
 * <p><b>The ALL-CAPS check on H1 is load-bearing, not cosmetic.</b> The document also
 * contains ordinary numbered list items ("1. Check submission logs: ...", "2. Check response
 * logs...") that would otherwise match the same leading "digit + dot" shape as a real H1
 * ("5. HEALTH CHECK PROCEDURES"). Requiring the remainder to be entirely uppercase letters
 * (ignoring digits/punctuation) is what tells them apart — confirmed against the real
 * document, where every true H1 is fully capitalised and every numbered list item is not.
 *
 * <p><b>Multi-line heading wraps.</b> Some headings wrap across 1–2 additional lines when the
 * title is long ("8. BLACKLIST API" / "DOCUMENTATION"; "4.1 Media VM Processes (Running on" /
 * "Media VMs: ...)"). A heading absorbs at most {@value #MAX_CONTINUATION_LINES} further
 * short lines, but only while there is no intervening blank line — this is deliberately
 * scoped to within a single page. One heading in the real document ("9. MOP — KCA
 * WHITELISTING" / "PROCEDURE (Etisalat UAE)") wraps its last fragment across a page break;
 * that fragment is not merged and instead becomes the first line of the section's body text.
 * That's a minor cosmetic loss on one heading's title, not a chunking-boundary error — the
 * section still starts in the right place with a recognisable title.
 */
public class HeadingAwareTextSplitter {

    private static final Logger logger = LoggerFactory.getLogger(HeadingAwareTextSplitter.class);

    /** H1: "4." or "13." at line start, remainder must be ALL-CAPS (checked separately). */
    private static final Pattern H1 = Pattern.compile("^(\\d{1,2})\\.(?!\\d)\\s+(.{1,80})$");
    /** H2: "4.1" or "12.3" at line start. Remainder is free-form (Title Case in practice). */
    private static final Pattern H2 = Pattern.compile("^(\\d{1,2}\\.\\d{1,2})\\s+(.{1,90})$");

    private static final int MAX_CONTINUATION_LINES = 2;
    /** A continuation/heading line longer than this is almost certainly body text, not a title. */
    private static final int MAX_HEADING_LINE_CHARS = 90;

    /** One detected section, in document order. */
    public record Section(String number, String heading, StringBuilder body) {}

    /**
     * @param pages  as returned by {@code PagePdfDocumentReader.get()} — one Document per PDF page
     * @param source file name, stamped into every chunk's metadata
     */
    public List<Document> split(List<Document> pages, String source) {
        List<Section> sections = finalSections(pages);
        List<Document> chunks = new ArrayList<>();
        for (Section s : sections) {
            String body = s.body().toString().trim();
            if (body.isEmpty()) continue; // a heading with no body (shouldn't happen, but don't emit an empty chunk)
            String content = s.heading().isEmpty()
                    ? body
                    : "Section " + s.number() + " " + s.heading() + "\n\n" + body;
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("source", source);
            meta.put("section", s.number());
            meta.put("heading", s.heading());
            chunks.add(new Document(content, meta));
        }
        logger.info("[RAG] HeadingAwareTextSplitter produced {} section chunk(s) from {} page(s) of {}",
                chunks.size(), pages.size(), source);
        return chunks;
    }

    /** Exposed separately from {@link #split} so the dry-run tool can print sections without
     *  needing to build embeddings. */
    public List<Section> detectSections(List<Document> pages) {
        List<Section> sections = new ArrayList<>();
        // A preamble section (number="") catches the title page / anything before the first
        // detected "1." heading, so no text is silently dropped.
        Section current = new Section("", "", new StringBuilder());
        sections.add(current);

        for (Document page : pages) {
            String[] rawLines = page.getText().split("\n", -1);
            for (int i = 0; i < rawLines.length; i++) {
                String line = normalize(rawLines[i]);
                if (line.isEmpty()) {
                    current.body().append('\n');
                    continue;
                }

                Matcher m1 = H1.matcher(line);
                Matcher m2;
                if (line.length() <= MAX_HEADING_LINE_CHARS && m1.matches() && isAllCapsRemainder(m1.group(2))) {
                    StringBuilder title = new StringBuilder(m1.group(2).trim());
                    i = absorbContinuations(rawLines, i, title, true);
                    current = new Section(m1.group(1), title.toString().trim(), new StringBuilder());
                    sections.add(current);
                } else if (line.length() <= MAX_HEADING_LINE_CHARS && (m2 = H2.matcher(line)).matches()) {
                    StringBuilder title = new StringBuilder(m2.group(2).trim());
                    i = absorbContinuations(rawLines, i, title, false);
                    current = new Section(m2.group(1), title.toString().trim(), new StringBuilder());
                    sections.add(current);
                } else {
                    current.body().append(line).append('\n');
                }
            }
        }
        return sections;
    }

    /**
     * {@link #detectSections} plus the Q&amp;A expansion below. This is what {@link #split}
     * actually chunks, and what the dry-run tool should print — the two must never diverge.
     */
    public List<Section> finalSections(List<Document> pages) {
        return expandQaSections(detectSections(pages));
    }

    /** A line starting a new FAQ entry: "Q: <question text> A: <answer text>" on one
     *  normalized line (short pairs) or across 2 physical lines (long ones — the continuation
     *  is plain body text with no "Q:"/"A:" marker of its own, so it is simply appended). */
    private static final Pattern QA_LINE = Pattern.compile("^Q:\\s*(.+?)\\s+A:\\s*(.+)$");

    /**
     * Any section whose body is a run of "Q: ... A: ..." pairs (the doc's FAQ, §12, is the
     * only one today — detected generically by content, not by hardcoding "12", so a future
     * FAQ-shaped section is handled the same way) is exploded into one chunk per question.
     * Each gets a synthetic sub-number ("12.1", "12.2", ...) since the source PDF has no real
     * numbering at this level. A section with 0 or 1 Q-lines is left exactly as detected —
     * the general §X/§X.Y sections must not be affected.
     */
    List<Section> expandQaSections(List<Section> sections) {
        List<Section> out = new ArrayList<>();
        for (Section s : sections) {
            String[] lines = s.body().toString().split("\n", -1);
            long qCount = 0;
            for (String raw : lines) if (QA_LINE.matcher(normalize(raw)).matches()) qCount++;

            if (qCount < 2) {
                out.add(s);
                continue;
            }

            int n = 0;
            Section faqCurrent = null;
            for (String raw : lines) {
                String line = normalize(raw);
                if (line.isEmpty()) continue;
                Matcher qa = QA_LINE.matcher(line);
                if (qa.matches()) {
                    n++;
                    String question = qa.group(1).trim();
                    faqCurrent = new Section(s.number() + "." + n, question, new StringBuilder());
                    faqCurrent.body().append("Q: ").append(question).append(" A: ").append(qa.group(2).trim());
                    out.add(faqCurrent);
                } else if (faqCurrent != null) {
                    // Continuation of a long answer that wrapped onto a second physical line.
                    faqCurrent.body().append(' ').append(line);
                }
            }
            logger.info("[RAG] section {} expanded into {} Q&A chunk(s)", s.number(), n);
        }
        return out;
    }

    /**
     * Looks ahead from a just-matched heading line for up to {@link #MAX_CONTINUATION_LINES}
     * wrapped fragments (see class doc), appends them to {@code title}, and returns the index
     * of the last line consumed so the caller's loop can skip past them.
     */
    private int absorbContinuations(String[] rawLines, int headingIdx, StringBuilder title, boolean requireAllCaps) {
        int consumed = headingIdx;
        for (int k = 1; k <= MAX_CONTINUATION_LINES; k++) {
            int idx = headingIdx + k;
            if (idx >= rawLines.length) break;
            String next = normalize(rawLines[idx]);
            if (next.isEmpty()) break;                              // blank line ends the heading block
            if (next.length() > MAX_HEADING_LINE_CHARS) break;       // too long to be a title fragment
            if (H1.matcher(next).matches() || H2.matcher(next).matches()) break; // next real heading
            if (requireAllCaps && !isAllCapsRemainder(next)) break;  // H1 continuations must stay all-caps
            title.append(' ').append(next);
            consumed = idx;
        }
        return consumed;
    }

    /**
     * Collapses runs of whitespace (the PDF layout stripper's column padding) to one space.
     *
     * <p>Also repairs a font-kerning artefact specific to this PDF: the glyph pair "1" next
     * to "1" gets an extra space inserted by the text extractor, so every occurrence of the
     * number 11 in the source renders as "1 1" ("1 1.", "1 1.1", "1 1.3" ...) — confirmed by
     * grepping the raw extracted text; "12"/"13" are unaffected, only repeated "1"s. Without
     * this, section 11 ("Troubleshooting Guide") and its five subsections silently fall
     * through into section 10.5's body instead of being detected as their own sections.
     * The fix is deliberately narrow: it only merges a single leading digit separated from a
     * following digit by one space (line-start only), so it can't misfire on real text like
     * "7   Media VMs" (digit followed by a letter, not a digit — no match).
     */
    private static String normalize(String line) {
        String trimmed = line.trim().replaceAll("\\s+", " ");
        return trimmed.replaceFirst("^(\\d)\\s(?=\\d)", "$1");
    }

    /** True if every LETTER in the string is uppercase (digits/punctuation ignored) — the
     *  discriminator between a real H1 heading and an ordinary "1. Do this" list item. */
    private static boolean isAllCapsRemainder(String s) {
        boolean sawLetter = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (Character.isLetter(c)) {
                sawLetter = true;
                if (Character.isLowerCase(c)) return false;
            }
        }
        return sawLetter;
    }
}
