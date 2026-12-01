package com.telemune.mcp.client.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * One persistent inbound-ESL connection to a single site's Teleswitch/FreeSWITCH — plain
 * blocking socket, no library, since the ESL "plain" wire protocol is a small, well-defined
 * text framing (this class implements exactly that framing — see {@link #readMessage}).
 *
 * <p><b>Inbound mode, not outbound.</b> We connect OUT to Teleswitch's ESL port and issue
 * commands/subscribe to events — the opposite of FreeSWITCH's "outbound" mode, where
 * FreeSWITCH would connect back to us per-call for call-control scripting. We only observe.
 *
 * <p><b>One connection per site, fully independent.</b> Different host, different password,
 * separate reconnect/backoff loop. A network blip on one site's Teleswitch never affects the
 * others — same degrade-one-not-all discipline as the MCP tool-server reachability filtering.
 *
 * <p><b>Verified against a protocol-accurate LOCAL MOCK server, not a real FreeSWITCH.</b>
 * This class implements the documented ESL "plain" framing (Content-Type/Content-Length
 * envelopes, auth handshake, event subscription) faithfully, and the handshake + parsing +
 * counting + reconnect logic below were exercised end-to-end against a mock server that
 * speaks the same framing. That proves this code's own logic is correct; it does NOT prove
 * wire-compatibility with a real FreeSWITCH build, which has never been reachable from this
 * environment. Treat "verified" and "verified against a real switch" as different claims.
 */
public class TeleswitchEslConnection {

    private static final Logger logger = LoggerFactory.getLogger(TeleswitchEslConnection.class);

    /** Only these two — never "event plain ALL", which floods the backend on a busy switch. */
    private static final String SUBSCRIBE_COMMAND = "event plain CHANNEL_CREATE CHANNEL_HANGUP";
    private static final long RECONNECT_BACKOFF_MS = 5000;
    private static final long SOCKET_CONNECT_TIMEOUT_MS = 4000;

    private final String site;
    private final String host;
    private final int port;
    private final String password;

    private final AtomicBoolean connected = new AtomicBoolean(false);
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicLong liveChannelCount = new AtomicLong(0);
    private final AtomicLong callsThisWindow = new AtomicLong(0);
    private volatile String lastError = "not started";
    private volatile Thread worker;

    public TeleswitchEslConnection(String site, String host, int port, String password) {
        this.site = site;
        this.host = host;
        this.port = port;
        this.password = password;
    }

    /** Starts the connect+handshake+read loop on a dedicated background thread. Returns
     *  immediately — connection happens asynchronously, same as the existing MCP client
     *  connections; callers read {@link #isConnected()} rather than blocking on startup. */
    public void start() {
        if (running.getAndSet(true)) return;
        worker = new Thread(this::runLoop, "esl-" + site);
        worker.setDaemon(true);
        worker.start();
    }

    public void stop() {
        running.set(false);
        Thread w = worker;
        if (w != null) w.interrupt();
    }

    public boolean isConnected() { return connected.get(); }
    public long getLiveChannelCount() { return connected.get() ? liveChannelCount.get() : 0; }
    public long getCallsThisWindow() { return callsThisWindow.get(); }
    public String getLastError() { return lastError; }
    public String getSite() { return site; }

    /** Resets the rolling window counter — called on a timer from the owning registry, same
     *  "periodic reset" shape as the existing DB-based calls-per-minute tile, not a sliding
     *  window; simplicity matches what this dashboard tile actually needs. */
    void resetWindow() { callsThisWindow.set(0); }

    private void runLoop() {
        while (running.get()) {
            try (Socket socket = new Socket()) {
                socket.connect(new java.net.InetSocketAddress(host, port), (int) SOCKET_CONNECT_TIMEOUT_MS);
                BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
                OutputStream out = socket.getOutputStream();

                Map<String, String> challenge = readMessage(in);
                if (!"auth/request".equals(challenge.get("Content-Type"))) {
                    throw new IOException("expected auth/request, got: " + challenge);
                }
                send(out, "auth " + password);
                Map<String, String> authReply = readMessage(in);
                String replyText = authReply.getOrDefault("Reply-Text", "");
                if (!replyText.startsWith("+OK")) {
                    lastError = "auth rejected: " + replyText;
                    logger.error("[ESL:{}] authentication rejected by {}:{} — {}", site, host, port, replyText);
                    // Wrong password is not a transient network problem — still back off and
                    // retry rather than giving up permanently, in case it gets fixed live.
                    sleepBackoff();
                    continue;
                }

                send(out, SUBSCRIBE_COMMAND);
                Map<String, String> subReply = readMessage(in);
                logger.info("[ESL:{}] connected to {}:{} — {}", site, host, port,
                        subReply.getOrDefault("Reply-Text", "subscribed"));
                connected.set(true);
                lastError = null;
                liveChannelCount.set(0); // fresh connection: don't carry over a stale count

                while (running.get()) {
                    Map<String, String> msg = readMessage(in);
                    String contentType = msg.get("Content-Type");
                    if ("text/event-plain".equals(contentType)) {
                        handleEvent(msg);
                    }
                    // command/reply and other envelope types (e.g. keepalive) are ignored —
                    // we only act on actual channel events.
                }
            } catch (Exception e) {
                connected.set(false);
                lastError = e.getClass().getSimpleName() + ": " + e.getMessage();
                logger.warn("[ESL:{}] connection to {}:{} lost/failed: {} — retrying in {}ms",
                        site, host, port, lastError, RECONNECT_BACKOFF_MS);
            }
            if (running.get()) sleepBackoff();
        }
    }

    private void handleEvent(Map<String, String> event) {
        String name = event.get("Event-Name");
        if ("CHANNEL_CREATE".equals(name)) {
            liveChannelCount.incrementAndGet();
            callsThisWindow.incrementAndGet();
        } else if ("CHANNEL_HANGUP".equals(name)) {
            long v = liveChannelCount.decrementAndGet();
            if (v < 0) liveChannelCount.set(0); // a HANGUP for a channel from before this
                                                 // connection existed shouldn't go negative
        }
    }

    private void sleepBackoff() {
        try {
            Thread.sleep(RECONNECT_BACKOFF_MS);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }

    private static void send(OutputStream out, String command) throws IOException {
        out.write((command + "\n\n").getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    /**
     * Reads one ESL "plain" message: a block of "Header: Value" lines terminated by a blank
     * line (the envelope), and — only if the envelope carries a Content-Length — that many
     * additional bytes read as a second block of "Header: Value" lines (the body, e.g. an
     * event's own headers), merged into the same map. This is the actual documented ESL wire
     * framing; every reply and every event arrives shaped exactly this way.
     */
    private static Map<String, String> readMessage(BufferedReader in) throws IOException {
        Map<String, String> headers = new HashMap<>();
        String line;
        while ((line = in.readLine()) != null && !line.isEmpty()) {
            int colon = line.indexOf(':');
            if (colon > 0) {
                headers.put(line.substring(0, colon).trim(), line.substring(colon + 1).trim());
            }
        }
        if (line == null) throw new IOException("socket closed while reading ESL message");

        String lengthHeader = headers.get("Content-Length");
        if (lengthHeader != null) {
            int length = Integer.parseInt(lengthHeader.trim());
            char[] buf = new char[length];
            int read = 0;
            while (read < length) {
                int n = in.read(buf, read, length - read);
                if (n < 0) throw new IOException("socket closed mid-body");
                read += n;
            }
            for (String bodyLine : new String(buf).split("\n")) {
                int colon = bodyLine.indexOf(':');
                if (colon > 0) {
                    headers.put(bodyLine.substring(0, colon).trim(), bodyLine.substring(colon + 1).trim());
                }
            }
        }
        return headers;
    }
}
