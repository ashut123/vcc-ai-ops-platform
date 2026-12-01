package com.telemune.mcp.client.service;

import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.io.File;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Recursively tails log files under a directory tree and records lines that look
 * like errors (ERROR / FATAL / SEVERE / Exception / Traceback). Built for the real
 * /home/vccuser/logs layout: logs live inside per-application subfolders and use
 * .log and .out extensions. Keeps a rolling list of recent matches for the dashboard.
 */
@Service
public class LogMonitorService {

    private static final Logger logger = LoggerFactory.getLogger(LogMonitorService.class);
    private static final Pattern ERROR_LINE =
        Pattern.compile("(?i)\\b(error|fatal|severe|exception|traceback)\\b");
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final int MAX_EVENTS = 200;
    private static final int MAX_DEPTH = 6;

    private final String logDir;

    // per-file read offset so we only read newly-appended lines each poll
    private final Map<String, Long> offsets = new HashMap<>();
    // newest-first rolling list of detected error events
    private final Deque<Map<String, Object>> events = new ArrayDeque<>();

    public LogMonitorService(@Value("${vcc.logs.dir:/home/Ashutosh/Development/AiLabs/.test-logs}") String logDir) {
        this.logDir = logDir;
    }

    @PostConstruct
    public void init() {
        logger.info("Log monitor watching directory tree: {}", logDir);
    }

    @Scheduled(fixedRate = 5000)
    public void poll() {
        Path root = Path.of(logDir);
        if (!Files.isDirectory(root)) {
            return; // directory not present here (e.g. running off the live server)
        }
        try (Stream<Path> stream = Files.walk(root, MAX_DEPTH)) {
            stream.filter(Files::isRegularFile)
                  .filter(LogMonitorService::isLogFile)
                  .filter(p -> !isArchived(root, p))
                  .forEach(p -> {
                      try {
                          scanFile(root, p.toFile());
                      } catch (Exception e) {
                          logger.debug("Skip log {}: {}", p, e.getMessage());
                      }
                  });
        } catch (Exception e) {
            logger.warn("Log walk failed for {}: {}", logDir, e.getMessage());
        }
    }

    /** A log we care about: name contains ".log" (incl. rotated app.log.1) or ends ".out". */
    private static boolean isLogFile(Path p) {
        String n = p.getFileName().toString().toLowerCase();
        return n.contains(".log") || n.endsWith(".out");
    }

    /** Skip dated archive folders like "XMLIVRControllerCallLogArc26_07_2024.d". */
    private static boolean isArchived(Path root, Path file) {
        Path rel = root.relativize(file);
        for (Path seg : rel) {
            if (seg.toString().toLowerCase().endsWith(".d")) return true;
        }
        return false;
    }

    private void scanFile(Path root, File f) throws Exception {
        String path = f.getAbsolutePath();
        long size = f.length();
        long last = offsets.getOrDefault(path, size); // first sight: start at EOF (only new lines)

        if (size < last) last = 0;      // rotated/truncated — re-read from start
        if (size == last) {
            offsets.put(path, size);
            return;
        }

        String display = root.relativize(f.toPath()).toString(); // e.g. VCCAdmin/vccadmin.log
        try (RandomAccessFile raf = new RandomAccessFile(f, "r")) {
            raf.seek(last);
            String line;
            while ((line = raf.readLine()) != null) {
                String decoded = new String(line.getBytes(StandardCharsets.ISO_8859_1), StandardCharsets.UTF_8);
                if (ERROR_LINE.matcher(decoded).find()) {
                    addEvent(display, decoded.trim());
                }
            }
            offsets.put(path, raf.getFilePointer());
        }
    }

    private synchronized void addEvent(String file, String text) {
        if (text.length() > 500) text = text.substring(0, 500) + "…";
        Map<String, Object> ev = new HashMap<>();
        ev.put("time", LocalDateTime.now().format(TS));
        ev.put("file", file);
        ev.put("line", text);
        events.addFirst(ev);
        while (events.size() > MAX_EVENTS) events.removeLast();
        logger.warn("Log error in {}: {}", file, text);
    }

    public synchronized List<Map<String, Object>> getEvents() {
        return new ArrayList<>(events);
    }

    public String getLogDir() {
        return logDir;
    }
}
