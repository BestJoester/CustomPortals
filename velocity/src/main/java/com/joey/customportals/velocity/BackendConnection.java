package com.joey.customportals.velocity;

import org.slf4j.Logger;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;

/**
 * Per-backend socket handler. Line-delimited UTF-8 protocol:
 *
 *   From backend, first line: HELLO &lt;serverName&gt; &lt;hmac-hex&gt;
 *     where hmac is HmacSHA256(secret, serverName) hex-encoded.
 *   Server replies: OK  or  ERR &lt;reason&gt;
 *
 * After auth, each line is a JSON message with at least a "target" field
 * naming the backend to route to. The coordinator does not parse the JSON
 * further — it just forwards the line verbatim.
 *
 * We extract "target" with a minimal scan to avoid pulling in a JSON lib.
 */
class BackendConnection {

    private final CoordinatorServer server;
    private final Logger logger;
    private final Socket socket;
    private final String secret;
    private BufferedReader in;
    private BufferedWriter out;
    private String serverName;
    private Thread readerThread;
    private volatile boolean closed;

    BackendConnection(CoordinatorServer server, Logger logger, Socket socket, String secret) {
        this.server = server;
        this.logger = logger;
        this.socket = socket;
        this.secret = secret;
    }

    void start() {
        readerThread = new Thread(this::run, "CustomPortals-Backend-Reader");
        readerThread.setDaemon(true);
        readerThread.start();
    }

    private void run() {
        try {
            in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            out = new BufferedWriter(new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8));

            String hello = in.readLine();
            if (hello == null || !hello.startsWith("HELLO ")) {
                reply("ERR expected HELLO");
                close();
                return;
            }
            String[] parts = hello.split(" ", 3);
            if (parts.length != 3) {
                reply("ERR malformed HELLO");
                close();
                return;
            }
            String name = parts[1];
            String providedHmac = parts[2];
            String expectedHmac = hmacHex(secret, name);
            if (!constantTimeEquals(providedHmac, expectedHmac)) {
                reply("ERR auth failed");
                logger.warn("Authentication failed for backend claiming name '{}'", name);
                close();
                return;
            }
            this.serverName = name;
            server.register(name, this);
            reply("OK");

            String line;
            while ((line = in.readLine()) != null) {
                String target = extractTarget(line);
                if (target == null) continue;
                if (!server.routeTo(target, line)) {
                    // Target not connected — send an error reply back to sender
                    String requestId = extractField(line, "requestId");
                    if (requestId != null) {
                        sendLine("{\"type\":\"error\",\"requestId\":\"" + requestId
                                + "\",\"target\":\"" + name + "\",\"reason\":\"target_not_connected\"}");
                    }
                }
            }
        } catch (IOException e) {
            if (!closed) logger.debug("Backend connection read error: {}", e.getMessage());
        } finally {
            close();
        }
    }

    synchronized boolean sendLine(String line) {
        if (closed || out == null) return false;
        try {
            out.write(line);
            out.write('\n');
            out.flush();
            return true;
        } catch (IOException e) {
            close();
            return false;
        }
    }

    private void reply(String line) {
        sendLine(line);
    }

    void close() {
        if (closed) return;
        closed = true;
        server.unregister(serverName, this);
        try { socket.close(); } catch (IOException ignored) {}
    }

    private static String hmacHex(String secret, String data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] out = mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(out);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static boolean constantTimeEquals(String a, String b) {
        if (a.length() != b.length()) return false;
        int result = 0;
        for (int i = 0; i < a.length(); i++) result |= a.charAt(i) ^ b.charAt(i);
        return result == 0;
    }

    /**
     * Cheap JSON field extractor — finds "key":"value" where value is a simple
     * string. Good enough because we control both ends of this protocol.
     */
    private static String extractField(String json, String key) {
        String needle = "\"" + key + "\"";
        int k = json.indexOf(needle);
        if (k < 0) return null;
        int colon = json.indexOf(':', k + needle.length());
        if (colon < 0) return null;
        int quote = json.indexOf('"', colon + 1);
        if (quote < 0) return null;
        int end = json.indexOf('"', quote + 1);
        if (end < 0) return null;
        return json.substring(quote + 1, end);
    }

    private static String extractTarget(String json) {
        return extractField(json, "target");
    }
}
