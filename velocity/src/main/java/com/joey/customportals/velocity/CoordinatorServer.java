package com.joey.customportals.velocity;

import org.slf4j.Logger;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Accepts TCP connections from Paper backends and routes JSON messages
 * between them. Each backend connects, authenticates with HMAC of its
 * server name using the shared secret, and keeps the connection alive.
 */
public class CoordinatorServer {

    private final Logger logger;
    private final String bindHost;
    private final int bindPort;
    private final String secret;
    private final Map<String, BackendConnection> backends = new ConcurrentHashMap<>();

    private ServerSocket serverSocket;
    private Thread acceptThread;
    private volatile boolean running;

    public CoordinatorServer(Logger logger, String bindHost, int bindPort, String secret) {
        this.logger = logger;
        this.bindHost = bindHost;
        this.bindPort = bindPort;
        this.secret = secret;
    }

    public void start() {
        try {
            serverSocket = new ServerSocket();
            serverSocket.setReuseAddress(true);
            serverSocket.bind(new InetSocketAddress(bindHost, bindPort));
        } catch (IOException e) {
            logger.error("Failed to bind coordinator socket", e);
            return;
        }
        running = true;
        acceptThread = new Thread(this::acceptLoop, "CustomPortals-Coordinator-Accept");
        acceptThread.setDaemon(true);
        acceptThread.start();
    }

    public void stop() {
        running = false;
        try {
            if (serverSocket != null) serverSocket.close();
        } catch (IOException ignored) {}
        for (BackendConnection conn : backends.values()) {
            conn.close();
        }
        backends.clear();
    }

    private void acceptLoop() {
        while (running) {
            try {
                Socket socket = serverSocket.accept();
                socket.setTcpNoDelay(true);
                BackendConnection conn = new BackendConnection(this, logger, socket, secret);
                conn.start();
            } catch (IOException e) {
                if (running) logger.error("Accept loop error", e);
            }
        }
    }

    /** Called by BackendConnection once it has authenticated. */
    void register(String serverName, BackendConnection conn) {
        BackendConnection existing = backends.put(serverName, conn);
        if (existing != null && existing != conn) {
            logger.info("Replacing existing connection for backend '{}'", serverName);
            existing.close();
        }
        logger.info("Backend '{}' connected to coordinator", serverName);
    }

    void unregister(String serverName, BackendConnection conn) {
        if (serverName != null && backends.get(serverName) == conn) {
            backends.remove(serverName);
            logger.info("Backend '{}' disconnected from coordinator", serverName);
        }
    }

    /** Route a JSON message line to the named backend. Returns true if delivered. */
    boolean routeTo(String targetServer, String jsonLine) {
        BackendConnection conn = backends.get(targetServer);
        if (conn == null) return false;
        return conn.sendLine(jsonLine);
    }

    String secret() {
        return secret;
    }
}
