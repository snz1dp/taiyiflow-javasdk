package io.taiyiflow.sdk.collaboration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 内嵌 Mock 协同 WS 服务端，用于离线重连 harness 与单测。
 *
 * <p>基于原生 {@link ServerSocket} 实现 RFC6455 握手升级与文本帧编解码
 * （客户端→服务端帧带掩码，服务端→客户端帧不带掩码）。
 * 支持脚本化下发事件（{@link #sendEvent}）、捕获客户端封套（{@link #sentFrames}）、
 * 模拟服务端断连（{@link #closeAbruptly}）与踢线（{@link #kick}）。</p>
 *
 * <p>仅用于测试，不对外暴露。</p>
 */
final class MockCollaborationServer {

    private static final String WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final ServerSocket serverSocket;
    private final Thread acceptThread;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicReference<Socket> currentSocket = new AtomicReference<>();
    private final AtomicReference<OutputStream> currentOut = new AtomicReference<>();
    private final List<String> sentFrames = new CopyOnWriteArrayList<>();
    private final CountDownLatch connectionReady = new CountDownLatch(1);

    // ── 边界场景模拟开关 ──
    /** accept 后延迟多少毫秒才完成 101 握手升级（模拟高延迟/慢网络握手）。 */
    private volatile long handshakeDelayMs = 0;
    /** 握手拒绝状态码：置位后对升级请求回 401（模拟凭证无效），不做 WS 升级。 */
    private volatile int handshakeRejectStatus = 0;
    /** 完成握手后保持静默：不发 ready、不回任何帧（模拟服务端假死/网络黑洞）。 */
    private volatile boolean silentAfterHandshake = false;
    /** 半开连接标志：置位后帧读取循环停止消费，socket 保持 ESTABLISHED（真半开）。 */
    private final AtomicBoolean halfOpen = new AtomicBoolean(false);
    /** 累计接受的连接数（含重连），用于断言重连确实发生。 */
    private final java.util.concurrent.atomic.AtomicInteger connectionCount =
            new java.util.concurrent.atomic.AtomicInteger(0);

    MockCollaborationServer() throws IOException {
        this.serverSocket = new ServerSocket();
        this.serverSocket.bind(new InetSocketAddress("127.0.0.1", 0));
        this.acceptThread = new Thread(this::acceptLoop, "mock-ws-accept");
        this.acceptThread.setDaemon(true);
    }

    void start() {
        if (running.compareAndSet(false, true)) {
            acceptThread.start();
        }
    }

    void stop() {
        if (running.compareAndSet(true, false)) {
            halfOpen.set(false); // 清除半开标志，让保持线程退出。
            closeCurrentSocket();
            // 唤醒静默/半开等待线程，使其尽快退出。
            synchronized (this) {
                notifyAll();
            }
            try {
                serverSocket.close();
            } catch (IOException ignored) {
            }
        }
    }

    int port() {
        return serverSocket.getLocalPort();
    }

    String baseUrl() {
        return "http://127.0.0.1:" + port();
    }

    /** 设置握手延迟（毫秒）：accept 后延迟此时长才完成 101 升级。须在 start() 前配置。 */
    void setHandshakeDelayMs(long delayMs) {
        this.handshakeDelayMs = Math.max(0, delayMs);
    }

    /** 设置握手拒绝状态码（如 401）：对升级请求回该状态码并关闭连接，不做 WS 升级。须在 start() 前配置。 */
    void setHandshakeRejectStatus(int status) {
        this.handshakeRejectStatus = Math.max(0, status);
    }

    /** 设置静默模式：完成握手后不发 ready、不回任何帧。须在 start() 前配置。 */
    void setSilentAfterHandshake(boolean silent) {
        this.silentAfterHandshake = silent;
    }

    /** 累计接受的连接数（含重连）。 */
    int connectionCount() {
        return connectionCount.get();
    }

    /** 等待客户端完成 WS 握手。 */
    boolean awaitConnection(long timeoutMs) throws InterruptedException {
        return connectionReady.await(timeoutMs, TimeUnit.MILLISECONDS);
    }

    /** 捕获的客户端封套（JSON 字符串）。 */
    List<String> sentFrames() {
        return List.copyOf(sentFrames);
    }

    /** 下发一个协同事件封套到当前连接。 */
    void sendEvent(String event, JsonNode payload) throws IOException {
        ObjectNode envelope = MAPPER.createObjectNode();
        envelope.put("type", "collaboration");
        envelope.put("event", event);
        envelope.set("payload", payload);
        sendText(MAPPER.writeValueAsString(envelope));
    }

    /** 下发 connection.ready。 */
    void sendReady() throws IOException {
        ObjectNode payload = MAPPER.createObjectNode();
        payload.put("client_id", "mock-client");
        payload.put("principal_id", "mock-principal");
        sendEvent("connection.ready", payload);
    }

    /** 模拟服务端断连（关闭底层 socket，发送 FIN，不发送 close 帧）。 */
    void closeAbruptly() {
        closeCurrentSocket();
    }

    /**
     * 模拟服务端进程崩溃/被强杀：用 SO_LINGER=0 让 close 发送 RST 而非 FIN。
     * 客户端会收到连接重置错误（onError），而非优雅关闭（onClose）。
     */
    void closeWithReset() {
        Socket s = currentSocket.getAndSet(null);
        currentOut.set(null);
        if (s != null) {
            try {
                // SO_LINGER 超时设 0：close 时立即发 RST，不走四次挥手 FIN。
                s.setSoLinger(true, 0);
                s.close();
            } catch (IOException ignored) {
            }
        }
    }

    /**
     * 模拟服务端优雅关闭：先下发 WS close 帧（opcode 0x8），再关闭 TCP。
     * 客户端应识别为正常关闭并触发 onClose。
     */
    void sendCloseFrame() throws IOException {
        Socket s = currentSocket.get();
        if (s != null && !s.isClosed()) {
            // 发送 close 帧（opcode 0x8），payload 为 2 字节状态码（1000 正常关闭）。
            byte[] closePayload = new byte[]{(byte) 0x03, (byte) 0xE8}; // 1000 = 0x03E8
            try {
                sendFrame(0x8, closePayload);
            } catch (IOException ignored) {
                // 连接可能已断开，忽略。
            }
            try {
                Thread.sleep(50); // 给客户端处理 close 帧的时间。
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
        closeCurrentSocket();
    }

    /**
     * 模拟真半开连接（half-open）：连接已建立后，服务端停止一切读写但保持
     * socket ESTABLISHED（不发 FIN、不发 RST）。客户端无法通过 TCP 信号感知，
     * 只能靠心跳/inbound silence timeout 探测。须在连接建立后调用。
     */
    void goHalfOpen() {
        this.silentAfterHandshake = true;
        // 标记当前连接线程进入半开保持：通过设置一个标志让帧读取循环停止消费。
        this.halfOpen.set(true);
    }

    /** 模拟踢线：下发 connection.kicked 后关闭连接。 */
    void kick(String reason) throws IOException, InterruptedException {
        ObjectNode payload = MAPPER.createObjectNode();
        payload.put("reason", reason);
        sendEvent("connection.kicked", payload);
        Thread.sleep(50);
        closeAbruptly();
    }

    private void closeCurrentSocket() {
        Socket s = currentSocket.getAndSet(null);
        currentOut.set(null);
        if (s != null) {
            try {
                s.close();
            } catch (IOException ignored) {
            }
        }
    }

    // ── 连接接受与握手 ──

    private void acceptLoop() {
        while (running.get()) {
            try {
                Socket socket = serverSocket.accept();
                handleConnection(socket);
            } catch (IOException e) {
                if (running.get()) {
                    // 意外错误，记录但继续
                }
                break;
            }
        }
    }

    private void handleConnection(Socket socket) {
        // 在独立线程中处理每条连接（支持重连：新连接替换旧连接）。
        Thread t = new Thread(() -> {
            OutputStream out = null;
            try {
                socket.setTcpNoDelay(true);
                InputStream in = socket.getInputStream();
                out = socket.getOutputStream();

                // 边界场景：握手延迟（模拟高延迟/慢网络，accept 后延迟才读升级请求）。
                long delay = handshakeDelayMs;
                if (delay > 0) {
                    try {
                        Thread.sleep(delay);
                    } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                    }
                }

                // 读取 HTTP 升级请求头。
                String key = readUpgradeRequest(in);
                if (key == null) {
                    socket.close();
                    return;
                }

                // 边界场景：握手拒绝（模拟凭证无效 401）——回状态码并关闭，不做 WS 升级。
                int rejectStatus = handshakeRejectStatus;
                if (rejectStatus > 0) {
                    String reason = rejectStatus == 401 ? "Unauthorized"
                            : rejectStatus == 403 ? "Forbidden" : "Error";
                    String response = "HTTP/1.1 " + rejectStatus + " " + reason + "\r\n"
                            + "Content-Length: 0\r\n"
                            + "Connection: close\r\n\r\n";
                    out.write(response.getBytes(StandardCharsets.US_ASCII));
                    out.flush();
                    socket.close();
                    return;
                }

                // 计算 Sec-WebSocket-Accept 并写 101 响应。
                String accept = Base64.getEncoder().encodeToString(sha1(key + WS_GUID));
                String response = "HTTP/1.1 101 Switching Protocols\r\n"
                        + "Upgrade: websocket\r\n"
                        + "Connection: Upgrade\r\n"
                        + "Sec-WebSocket-Accept: " + accept + "\r\n\r\n";
                out.write(response.getBytes(StandardCharsets.US_ASCII));
                out.flush();

                // 注册为当前连接（替换旧连接）。
                Socket old = currentSocket.getAndSet(socket);
                if (old != null && old != socket) {
                    try { old.close(); } catch (IOException ignored) { }
                }
                currentOut.set(out);
                connectionCount.incrementAndGet();
                connectionReady.countDown();

                // 边界场景：静默模式——握手完成但保持连接、不回任何帧、不进入帧处理，
                // 模拟服务端假死/网络黑洞，用于触发客户端 inbound silence timeout。
                if (silentAfterHandshake) {
                    // 阻塞保持连接直到服务端关闭或客户端断开。
                    synchronized (MockCollaborationServer.this) {
                        while (running.get() && !socket.isClosed()) {
                            try {
                                MockCollaborationServer.this.wait(500);
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                                break;
                            }
                        }
                    }
                    return;
                }

                // 进入帧读取循环。
                readFrameLoop(in);
            } catch (IOException e) {
                // 连接关闭或错误。
            } finally {
                currentSocket.compareAndSet(socket, null);
                currentOut.compareAndSet(out, null);
                try { socket.close(); } catch (IOException ignored) { }
            }
        }, "mock-ws-conn");
        t.setDaemon(true);
        t.start();
    }

    /** 读取 HTTP 升级请求，返回 Sec-WebSocket-Key 值；非升级请求返回 null。 */
    private String readUpgradeRequest(InputStream in) throws IOException {
        StringBuilder line = new StringBuilder();
        int c;
        // 读请求行。
        while ((c = in.read()) != -1) {
            if (c == '\r') continue;
            if (c == '\n') break;
            line.append((char) c);
        }
        String requestLine = line.toString();
        if (!requestLine.startsWith("GET ")) {
            return null;
        }

        // 读请求头。
        String key = null;
        while ((c = in.read()) != -1) {
            if (c == '\r') continue;
            if (c == '\n') break;
            line.setLength(0);
            line.append((char) c);
            // 继续读到行尾。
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

    // ── WebSocket 帧读取 ──

    private void readFrameLoop(InputStream in) throws IOException {
        while (running.get()) {
            // 半开连接：停止消费帧、停止响应，但保持 socket ESTABLISHED（不发 FIN/RST）。
            // 客户端只能靠心跳/inbound silence timeout 探测连接已不可用。
            if (halfOpen.get()) {
                awaitHalfOpen();
                break;
            }
            int b0 = in.read();
            if (b0 == -1) break;
            int b1 = in.read();
            if (b1 == -1) break;

            int opcode = b0 & 0x0F;
            boolean masked = (b1 & 0x80) != 0;
            int len = b1 & 0x7F;
            if (len == 126) {
                len = (in.read() << 8) | in.read();
            } else if (len == 127) {
                len = 0;
                for (int i = 0; i < 8; i++) {
                    len = (len << 8) | in.read();
                }
            }
            byte[] mask = new byte[4];
            if (masked) {
                readFully(in, mask, 4);
            }
            byte[] payload = new byte[len];
            readFully(in, payload, len);
            if (masked) {
                for (int i = 0; i < len; i++) {
                    payload[i] ^= mask[i % 4];
                }
            }

            if (opcode == 0x8) { // close
                break;
            }
            if (opcode == 0x9) { // ping → pong
                sendFrame(0xA, payload);
                continue;
            }
            if (opcode == 0x1) { // text
                String json = new String(payload, StandardCharsets.UTF_8);
                sentFrames.add(json);
                handleClientFrame(json);
            }
            // opcode 0x2 (binary) 忽略。
        }
    }

    private void handleClientFrame(String json) {
        // 客户端封套仅记录，不额外处理。
        // ack 类封套（task.ack / notification.ack / resume ack）已在 sentFrames 中可查。
    }

    /**
     * 半开保持：不读不写、不关闭 socket，仅等待 stop() 唤醒或半开标志清除。
     * 模拟服务端进程假死/拔网线——TCP 连接在两端仍 ESTABLISHED，但服务端不再响应。
     */
    private void awaitHalfOpen() {
        synchronized (this) {
            while (running.get() && halfOpen.get() && !Thread.currentThread().isInterrupted()) {
                try {
                    wait(500);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
    }

    // ── WebSocket 帧发送 ──

    private void sendText(String text) throws IOException {
        sendFrame(0x1, text.getBytes(StandardCharsets.UTF_8));
    }

    private void sendFrame(int opcode, byte[] payload) throws IOException {
        Socket s = currentSocket.get();
        if (s == null || s.isClosed()) {
            throw new IOException("No active connection");
        }
        OutputStream out = s.getOutputStream();
        synchronized (out) {
            out.write(0x80 | opcode); // FIN + opcode
            if (payload.length < 126) {
                out.write(payload.length);
            } else if (payload.length < 65536) {
                out.write(126);
                out.write((payload.length >>> 8) & 0xFF);
                out.write(payload.length & 0xFF);
            } else {
                out.write(127);
                for (int i = 56; i >= 0; i -= 8) {
                    out.write((int) ((payload.length >>> i) & 0xFF));
                }
            }
            out.write(payload);
            out.flush();
        }
    }

    // ── 工具方法 ──

    private static void readFully(InputStream in, byte[] buf, int len) throws IOException {
        int off = 0;
        while (off < len) {
            int r = in.read(buf, off, len - off);
            if (r == -1) throw new EOFException("Unexpected EOF");
            off += r;
        }
    }

    private static byte[] sha1(String input) throws IOException {
        try {
            return MessageDigest.getInstance("SHA-1").digest(input.getBytes(StandardCharsets.US_ASCII));
        } catch (Exception e) {
            throw new IOException(e);
        }
    }
}