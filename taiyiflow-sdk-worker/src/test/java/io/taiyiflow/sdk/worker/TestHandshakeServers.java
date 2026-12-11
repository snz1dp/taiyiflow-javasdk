package io.taiyiflow.sdk.worker;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;

/**
 * Minimal WS handshake fixtures for OBS-XD-2 worker startup diagnostics tests.
 * Test-only; not part of the public SDK surface.
 */
final class TestHandshakeServers {

    private TestHandshakeServers() {
    }

    /** Server that rejects every WS upgrade with an HTTP status (default 401). */
    static final class RejectingHandshakeServer implements AutoCloseable {

        private final ServerSocket serverSocket;
        private final Thread acceptThread;
        private volatile boolean running = false;

        RejectingHandshakeServer(int rejectStatus) throws IOException {
            this.serverSocket = new ServerSocket();
            this.serverSocket.bind(new InetSocketAddress("127.0.0.1", 0));
            this.acceptThread = new Thread(() -> acceptLoop(rejectStatus), "test-ws-reject-accept");
            this.acceptThread.setDaemon(true);
        }

        void start() {
            if (!running) {
                running = true;
                acceptThread.start();
            }
        }

        void stop() {
            running = false;
            try {
                serverSocket.close();
            } catch (IOException ignored) {
            }
        }

        @Override
        public void close() {
            stop();
        }

        String baseUrl() {
            return "http://127.0.0.1:" + serverSocket.getLocalPort();
        }

        private void acceptLoop(int rejectStatus) {
            while (running) {
                try {
                    Socket socket = serverSocket.accept();
                    Thread t = new Thread(() -> handle(socket, rejectStatus), "test-ws-reject-conn");
                    t.setDaemon(true);
                    t.start();
                } catch (IOException e) {
                    if (running) {
                        // unexpected; keep looping
                    }
                    return;
                }
            }
        }

        private void handle(Socket socket, int rejectStatus) {
            try (Socket s = socket) {
                s.setTcpNoDelay(true);
                InputStream in = s.getInputStream();
                OutputStream out = s.getOutputStream();
                String key = readUpgradeRequest(in);
                if (key == null) {
                    return;
                }
                String reason = rejectStatus == 401 ? "Unauthorized"
                        : rejectStatus == 403 ? "Forbidden" : "Error";
                String response = "HTTP/1.1 " + rejectStatus + " " + reason + "\r\n"
                        + "Content-Length: 0\r\n"
                        + "Connection: close\r\n\r\n";
                out.write(response.getBytes(StandardCharsets.US_ASCII));
                out.flush();
            } catch (IOException ignored) {
            }
        }

        /** Read the HTTP upgrade request; return the Sec-WebSocket-Key or null. */
        private static String readUpgradeRequest(InputStream in) throws IOException {
            StringBuilder line = new StringBuilder();
            int c;
            while ((c = in.read()) != -1) {
                if (c == '\r') continue;
                if (c == '\n') break;
                line.append((char) c);
            }
            String requestLine = line.toString();
            if (!requestLine.startsWith("GET ")) {
                return null;
            }
            String key = null;
            while ((c = in.read()) != -1) {
                if (c == '\r') continue;
                if (c == '\n') break;
                line.setLength(0);
                line.append((char) c);
                int d;
                while ((d = in.read()) != -1) {
                    if (d == '\r') continue;
                    if (d == '\n') break;
                    line.append((char) d);
                }
                String header = line.toString();
                int colon = header.indexOf(':');
                if (colon > 0) {
                    String name = header.substring(0, colon).trim().toLowerCase();
                    String value = header.substring(colon + 1).trim();
                    if ("sec-websocket-key".equals(name)) {
                        key = value;
                    }
                }
            }
            return key;
        }
    }

    /** Server that completes the WS handshake but never sends connection.ready (silent). */
    static final class SilentHandshakeServer implements AutoCloseable {

        private static final String WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";

        private final ServerSocket serverSocket;
        private final Thread acceptThread;
        private volatile boolean running = false;

        SilentHandshakeServer() throws IOException {
            this.serverSocket = new ServerSocket();
            this.serverSocket.bind(new InetSocketAddress("127.0.0.1", 0));
            this.acceptThread = new Thread(this::acceptLoop, "test-ws-silent-accept");
            this.acceptThread.setDaemon(true);
        }

        void start() {
            if (!running) {
                running = true;
                acceptThread.start();
            }
        }

        void stop() {
            running = false;
            try {
                serverSocket.close();
            } catch (IOException ignored) {
            }
        }

        @Override
        public void close() {
            stop();
        }

        String baseUrl() {
            return "http://127.0.0.1:" + serverSocket.getLocalPort();
        }

        private void acceptLoop() {
            while (running) {
                try {
                    Socket socket = serverSocket.accept();
                    Thread t = new Thread(() -> handle(socket), "test-ws-silent-conn");
                    t.setDaemon(true);
                    t.start();
                } catch (IOException e) {
                    if (running) {
                        // unexpected; keep looping
                    }
                    return;
                }
            }
        }

        private void handle(Socket socket) {
            try (Socket s = socket) {
                s.setTcpNoDelay(true);
                InputStream in = s.getInputStream();
                OutputStream out = s.getOutputStream();
                String key = readUpgradeRequest(in);
                if (key == null) {
                    return;
                }
                String accept = Base64.getEncoder().encodeToString(sha1(key + WS_GUID));
                String response = "HTTP/1.1 101 Switching Protocols\r\n"
                        + "Upgrade: websocket\r\n"
                        + "Connection: Upgrade\r\n"
                        + "Sec-WebSocket-Accept: " + accept + "\r\n\r\n";
                out.write(response.getBytes(StandardCharsets.US_ASCII));
                out.flush();
                // Silent: keep the connection open without sending anything.
                synchronized (this) {
                    while (running && !s.isClosed()) {
                        try {
                            wait(500);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            return;
                        }
                    }
                }
            } catch (IOException ignored) {
            }
        }

        private static String readUpgradeRequest(InputStream in) throws IOException {
            StringBuilder line = new StringBuilder();
            int c;
            while ((c = in.read()) != -1) {
                if (c == '\r') continue;
                if (c == '\n') break;
                line.append((char) c);
            }
            String requestLine = line.toString();
            if (!requestLine.startsWith("GET ")) {
                return null;
            }
            String key = null;
            while ((c = in.read()) != -1) {
                if (c == '\r') continue;
                if (c == '\n') break;
                line.setLength(0);
                line.append((char) c);
                int d;
                while ((d = in.read()) != -1) {
                    if (d == '\r') continue;
                    if (d == '\n') break;
                    line.append((char) d);
                }
                String header = line.toString();
                int colon = header.indexOf(':');
                if (colon > 0) {
                    String name = header.substring(0, colon).trim().toLowerCase();
                    String value = header.substring(colon + 1).trim();
                    if ("sec-websocket-key".equals(name)) {
                        key = value;
                    }
                }
            }
            return key;
        }

        private static byte[] sha1(String input) throws IOException {
            try {
                return MessageDigest.getInstance("SHA-1").digest(input.getBytes(StandardCharsets.US_ASCII));
            } catch (Exception e) {
                throw new IOException(e);
            }
        }
    }
}