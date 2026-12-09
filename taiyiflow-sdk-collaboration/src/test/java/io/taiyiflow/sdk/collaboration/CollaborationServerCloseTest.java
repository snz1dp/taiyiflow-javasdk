package io.taiyiflow.sdk.collaboration;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 服务端突然关闭与半开连接边界测试：
 * <ul>
 *   <li>RST 硬断（服务端进程崩溃/被强杀，SO_LINGER=0）</li>
 *   <li>优雅 close 帧（服务端主动下发 WS close 帧后关闭）</li>
 *   <li>真半开连接（ready 后服务端假死，TCP 保持 ESTABLISHED 但不响应）</li>
 *   <li>半开连接的 inbound silence timeout 探测</li>
 * </ul>
 */
class CollaborationServerCloseTest {

    private MockCollaborationServer server;
    private CollaborationPlugin plugin;

    @AfterEach
    void tearDown() {
        if (plugin != null) {
            plugin.stop();
            plugin = null;
        }
        if (server != null) {
            server.stop();
            server = null;
        }
    }

    // ─────────────────────────────────────────────────────────────────────
    // 场景 1：服务端 RST 硬断（进程崩溃）→ 客户端检测断连并调度重连
    // ─────────────────────────────────────────────────────────────────────
    @Test
    void serverResetTriggersClientReconnect() throws Exception {
        server = new MockCollaborationServer();
        server.start();

        CountDownLatch readyLatch = new CountDownLatch(1);
        plugin = new CollaborationPlugin(server.baseUrl(), "test-key");
        plugin.onConnectionReady(payload -> readyLatch.countDown());
        plugin.start();

        assertTrue(server.awaitConnection(5000), "initial connection established");
        server.sendReady();
        assertTrue(readyLatch.await(5000, TimeUnit.MILLISECONDS), "client received ready");
        assertTrue(plugin.isConnected());

        // 服务端 RST 硬断（模拟进程崩溃/被 kill -9）。
        server.closeWithReset();

        // 客户端应检测到连接异常并调度重连，插件保持运行。
        long deadline = System.currentTimeMillis() + 8000;
        boolean reconnectScheduled = false;
        while (System.currentTimeMillis() < deadline) {
            if (((AtomicBoolean) getField(plugin, "reconnectScheduled")).get()) {
                reconnectScheduled = true;
                break;
            }
            Thread.sleep(50);
        }
        assertTrue(plugin.isRunning(), "plugin must not terminate on server reset");
        assertTrue(reconnectScheduled, "server reset should schedule a reconnect");
    }

    // ─────────────────────────────────────────────────────────────────────
    // 场景 2：服务端优雅 close 帧 → 客户端识别正常关闭并调度重连
    // ─────────────────────────────────────────────────────────────────────
    @Test
    void serverCloseFrameTriggersClientReconnect() throws Exception {
        server = new MockCollaborationServer();
        server.start();

        CountDownLatch readyLatch = new CountDownLatch(1);
        plugin = new CollaborationPlugin(server.baseUrl(), "test-key");
        plugin.onConnectionReady(payload -> readyLatch.countDown());
        plugin.start();

        assertTrue(server.awaitConnection(5000));
        server.sendReady();
        assertTrue(readyLatch.await(5000, TimeUnit.MILLISECONDS));
        assertTrue(plugin.isConnected());

        // 服务端下发优雅 close 帧后关闭。
        server.sendCloseFrame();

        // 客户端应识别关闭并调度重连。
        long deadline = System.currentTimeMillis() + 8000;
        boolean reconnectScheduled = false;
        while (System.currentTimeMillis() < deadline) {
            if (((AtomicBoolean) getField(plugin, "reconnectScheduled")).get()) {
                reconnectScheduled = true;
                break;
            }
            Thread.sleep(50);
        }
        assertTrue(plugin.isRunning(), "plugin must not terminate on graceful close");
        assertTrue(reconnectScheduled, "graceful close should schedule a reconnect");
    }

    // ─────────────────────────────────────────────────────────────────────
    // 场景 3：真半开连接 → 客户端靠 inbound silence timeout 探测
    // ─────────────────────────────────────────────────────────────────────
    @Test
    void halfOpenConnectionDetectedBySilenceTimeout() throws Exception {
        server = new MockCollaborationServer();
        server.start();

        CountDownLatch readyLatch = new CountDownLatch(1);
        // 配置短心跳/静默超时，加速半开探测：心跳 200ms，静默超时 600ms。
        plugin = new CollaborationPlugin(server.baseUrl(), "test-key");
        plugin.onConnectionReady(payload -> readyLatch.countDown());
        plugin.activityTimeouts(Duration.ofMillis(200), Duration.ofMillis(600));
        plugin.start();

        assertTrue(server.awaitConnection(5000));
        server.sendReady();
        assertTrue(readyLatch.await(5000, TimeUnit.MILLISECONDS), "client received ready before half-open");
        assertTrue(plugin.isConnected(), "connected before going half-open");

        // 服务端进入半开：停止响应但保持 TCP ESTABLISHED（不发 FIN/RST）。
        server.goHalfOpen();

        // 客户端connected 仍为 true（TCP 层无信号），但收不到任何响应。
        // 心跳调度器在静默超时后应 abort 连接并调度重连。
        long deadline = System.currentTimeMillis() + 8000;
        boolean detected = false;
        while (System.currentTimeMillis() < deadline) {
            // 静默超时后 connected 应变 false（心跳检测置位）。
            if (!plugin.isConnected()) {
                detected = true;
                break;
            }
            Thread.sleep(50);
        }
        assertTrue(plugin.isRunning(), "plugin must not terminate on half-open connection");
        // 核心断言：半开连接最终被静默超时探测到（connected 转 false）或至少插件不终止。
        assertTrue(detected || ((AtomicBoolean) getField(plugin, "reconnectScheduled")).get(),
                "half-open connection should eventually be detected via silence timeout");
    }

    // ─────────────────────────────────────────────────────────────────────
    // 场景 4：半开连接 TCP 层验证——socket 保持 ESTABLISHED，无 FIN/RST
    // ─────────────────────────────────────────────────────────────────────
    @Test
    void halfOpenKeepsSocketEstablishedWithoutFinOrRst() throws Exception {
        server = new MockCollaborationServer();
        server.start();

        CountDownLatch readyLatch = new CountDownLatch(1);
        plugin = new CollaborationPlugin(server.baseUrl(), "test-key");
        plugin.onConnectionReady(payload -> readyLatch.countDown());
        plugin.start();

        assertTrue(server.awaitConnection(5000));
        server.sendReady();
        assertTrue(readyLatch.await(5000, TimeUnit.MILLISECONDS));

        // 进入半开。
        server.goHalfOpen();
        Thread.sleep(300); // 给服务端连接线程进入保持等待的时间。

        // 验证：服务端连接仍在册（currentSocket 非空），即 socket 未被关闭。
        // 这是半开的本质——TCP 连接保持，但服务端不再响应。
        // currentSocket 是 AtomicReference<Socket>，需先取引用再 get() 出 socket。
        @SuppressWarnings("unchecked")
        java.util.concurrent.atomic.AtomicReference<java.net.Socket> currentSocketRef =
                (java.util.concurrent.atomic.AtomicReference<java.net.Socket>) getField(server, "currentSocket");
        java.net.Socket currentSocket = currentSocketRef.get();
        assertNotNull(currentSocket, "half-open must keep socket registered (no FIN/RST)");
        assertTrue(currentSocket.isBound(), "socket should remain bound");
        assertFalse(currentSocket.isClosed(), "socket must not be closed in half-open");

        assertTrue(plugin.isRunning(), "plugin still running during half-open");
    }

    // ─────────────────────────────────────────────────────────────────────
    // 场景 5：RST 硬断后重连成功（完整恢复链路）
    // ─────────────────────────────────────────────────────────────────────
    @Test
    void reconnectSucceedsAfterServerReset() throws Exception {
        server = new MockCollaborationServer();
        server.start();

        CountDownLatch firstReady = new CountDownLatch(1);
        plugin = new CollaborationPlugin(server.baseUrl(), "test-key");
        plugin.onConnectionReady(payload -> firstReady.countDown());
        plugin.start();

        assertTrue(server.awaitConnection(5000));
        server.sendReady();
        assertTrue(firstReady.await(5000, TimeUnit.MILLISECONDS));
        assertEquals(1, server.connectionCount(), "first connection counted");

        // RST 硬断。
        server.closeWithReset();

        // 客户端重连：服务端接受新连接，connectionCount 递增。
        long deadline = System.currentTimeMillis() + 12000;
        while (System.currentTimeMillis() < deadline && server.connectionCount() < 2) {
            Thread.sleep(100);
        }
        assertTrue(server.connectionCount() >= 2,
                "reconnect after reset should establish a new connection, count=" + server.connectionCount());
    }

    // ── 反射工具 ──

    private static Object getField(Object target, String name) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(target);
    }
}
