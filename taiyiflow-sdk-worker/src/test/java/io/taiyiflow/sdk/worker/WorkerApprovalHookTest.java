package io.taiyiflow.sdk.worker;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.taiyiflow.sdk.core.dispatch.ApprovalSuspendedException;
import io.taiyiflow.sdk.core.dispatch.ToolDispatcher;
import io.taiyiflow.sdk.core.plugin.PluginManager;
import io.taiyiflow.sdk.hooks.PermissionHook;
import io.taiyiflow.sdk.hooks.PermissionPolicy;
import io.taiyiflow.sdk.transport.envelope.ToolCall;
import io.taiyiflow.sdk.transport.envelope.ToolResult;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WorkerApprovalHookTest {
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void missingPlatformAdapterFailsOnlyApprovalRequiredCalls() throws Exception {
        WorkerApprovalHook hook = hook(ApprovalChannel.PLATFORM, null, null);

        assertEquals(PermissionHook.Decision.ALLOW,
                hook.onPermission("session-1", call("read_file")).get(1, TimeUnit.SECONDS));
        ExecutionException error = assertThrows(ExecutionException.class,
                () -> hook.onPermission("session-1", call("write_file")).get(1, TimeUnit.SECONDS));
        assertTrue(error.getCause().getMessage().contains("Platform approval is unavailable"));
    }

    @Test
    void platformAdapterDoesNotRequireSeparateAudit() throws Exception {
        WorkerApprovalHook hook = hook(ApprovalChannel.PLATFORM,
                (sessionId, toolCall) -> CompletableFuture.completedFuture(PermissionHook.Decision.ALLOW), null);

        assertEquals(PermissionHook.Decision.ALLOW,
                hook.onPermission("session-1", call("write_file")).get(1, TimeUnit.SECONDS));
    }

    @Test
    void localDecisionIsNotRequestedWhenPlatformAuditIsMissing() {
        AtomicBoolean callbackInvoked = new AtomicBoolean();
        WorkerApprovalHook hook = hook(ApprovalChannel.LOCAL_CALLBACK, (sessionId, toolCall) -> {
            callbackInvoked.set(true);
            return CompletableFuture.completedFuture(PermissionHook.Decision.ALLOW);
        }, null);

        ExecutionException error = assertThrows(ExecutionException.class,
                () -> hook.onPermission("session-1", call("write_file")).get(1, TimeUnit.SECONDS));
        assertTrue(error.getCause().getMessage().contains("approvalAudit"));
        assertFalse(callbackInvoked.get());
    }

    @Test
    void localAllowWaitsForPlatformAudit() throws Exception {
        CompletableFuture<Void> auditCompletion = new CompletableFuture<>();
        AtomicReference<PermissionHook.Decision> audited = new AtomicReference<>();
        WorkerApprovalHook hook = hook(ApprovalChannel.LOCAL_CALLBACK,
                (sessionId, toolCall) -> CompletableFuture.completedFuture(PermissionHook.Decision.ALLOW),
                (sessionId, toolCall, decision) -> {
                    audited.set(decision);
                    return auditCompletion;
                });

        CompletableFuture<PermissionHook.Decision> decision = hook.onPermission("session-1", call("write_file"));
        assertFalse(decision.isDone());
        assertEquals(PermissionHook.Decision.ALLOW, audited.get());
        auditCompletion.complete(null);
        assertEquals(PermissionHook.Decision.ALLOW, decision.get(1, TimeUnit.SECONDS));
    }

    // --- desktop approval forwarding: ASK without a handler suspends the call ---

    private static final class FakeLookup implements DesktopApprovalForwarder.SuspendedCallLookup {
        private final Map<String, String> statuses = new HashMap<>();
        private final List<String> lookups = new ArrayList<>();
        private boolean supported = true;

        @Override
        public String status(String runId, String callId) {
            lookups.add(runId + "/" + callId);
            return statuses.getOrDefault(callId, "");
        }
    }

    private WorkerApprovalHook forwardingHook(FakeLookup lookup) {
        return new WorkerApprovalHook(PermissionPolicy.CONFIRM, ApprovalChannel.PLATFORM, null, null,
                new DesktopApprovalForwarder(() -> lookup.supported, lookup));
    }

    private ToolCall writeCall(String callId) {
        ToolCall call = new ToolCall(callId, "write_file", mapper.createObjectNode().put("path", "a.txt"));
        call.setRunId("run-1");
        return call;
    }

    @Test
    void askWithoutHandlerSuspendsAndPassesTheIdenticalCallOnce() throws Exception {
        FakeLookup lookup = new FakeLookup();
        WorkerApprovalHook hook = forwardingHook(lookup);

        ExecutionException suspended = assertThrows(ExecutionException.class,
                () -> hook.evaluate("session-1", writeCall("call-1")).get(1, TimeUnit.SECONDS));
        assertTrue(suspended.getCause() instanceof ApprovalSuspendedException);
        assertTrue(suspended.getCause().getMessage().contains("write_file"));
        assertTrue(suspended.getCause().getMessage().contains("a.txt"));

        lookup.statuses.put("call-1", "success");
        assertEquals(PermissionHook.Decision.ALLOW,
                hook.onPermission("session-1", writeCall("call-2")).get(1, TimeUnit.SECONDS));
        assertEquals(List.of("run-1/call-1"), lookup.lookups);

        assertThrows(ExecutionException.class,
                () -> hook.evaluate("session-1", writeCall("call-3")).get(1, TimeUnit.SECONDS));
    }

    @Test
    void rejectedApprovalIsAskedAgainAndPendingApprovalDeniesTheCall() throws Exception {
        FakeLookup lookup = new FakeLookup();
        lookup.statuses.put("call-1", "error");
        WorkerApprovalHook hook = forwardingHook(lookup);

        assertThrows(ExecutionException.class,
                () -> hook.evaluate("session-1", writeCall("call-1")).get(1, TimeUnit.SECONDS));
        assertThrows(ExecutionException.class,
                () -> hook.evaluate("session-1", writeCall("call-2")).get(1, TimeUnit.SECONDS));
        assertEquals(List.of("run-1/call-1"), lookup.lookups);

        lookup.statuses.put("call-2", "waiting");
        PermissionHook.PermissionResult pending = hook.evaluate("session-1", writeCall("call-3")).get(1, TimeUnit.SECONDS);
        assertEquals(PermissionHook.Decision.DENY, pending.decision());
        assertEquals("Approval is still pending in the desktop approval panel", pending.reason());
    }

    @Test
    void forwardingFallsBackToUnavailableWhenPlatformCannotSuspend() throws Exception {
        FakeLookup lookup = new FakeLookup();
        lookup.supported = false;
        WorkerApprovalHook hook = forwardingHook(lookup);

        ExecutionException error = assertThrows(ExecutionException.class,
                () -> hook.evaluate("session-1", writeCall("call-1")).get(1, TimeUnit.SECONDS));
        assertTrue(error.getCause().getMessage().contains("Platform approval is unavailable"));
    }

    @Test
    void configuredHandlerStillWinsOverForwarding() throws Exception {
        FakeLookup lookup = new FakeLookup();
        WorkerApprovalHook hook = new WorkerApprovalHook(PermissionPolicy.CONFIRM, ApprovalChannel.PLATFORM,
                (sessionId, toolCall) -> CompletableFuture.completedFuture(PermissionHook.Decision.ALLOW), null,
                new DesktopApprovalForwarder(() -> lookup.supported, lookup));

        assertEquals(PermissionHook.Decision.ALLOW,
                hook.onPermission("session-1", writeCall("call-1")).get(1, TimeUnit.SECONDS));
        assertTrue(lookup.lookups.isEmpty());
    }

    @Test
    void dispatcherReportsTheSuspendedCallInsteadOfFailing() {
        FakeLookup lookup = new FakeLookup();
        PluginManager pm = new PluginManager();
        pm.register("write_file", call -> ToolResult.success(call.getId(), mapper.createObjectNode()));
        ToolDispatcher dispatcher = new ToolDispatcher(pm, List.of(), List.of(forwardingHook(lookup)));

        ToolResult result = dispatcher.dispatch("session-1", writeCall("call-1"));
        assertNull(result.getError());
        assertNotNull(result.getSuspend());
        assertTrue(result.getSuspend().getResponse().contains("write_file"));

        lookup.statuses.put("call-1", "success");
        assertTrue(dispatcher.dispatch("session-1", writeCall("call-2")).isSuccess());
    }

    private WorkerApprovalHook hook(ApprovalChannel channel, PermissionHook handler, ApprovalAudit audit) {
        return new WorkerApprovalHook(PermissionPolicy.CONFIRM, channel, handler, audit);
    }

    private ToolCall call(String name) {
        return new ToolCall("call-1", name, mapper.createObjectNode());
    }
}
