package io.taiyiflow.sdk.transport.envelope;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class StreamEventTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void parseMessageEvent() throws Exception {
        String json = "{\"event\":\"message\",\"data\":{\"chunk\":\"Hello\"}}";
        StreamEvent event = mapper.readValue(json, StreamEvent.class);
        assertEquals("message", event.getEvent());
        assertTrue(event.isMessage());
        assertFalse(event.isHeartbeat());
        assertEquals("Hello", event.getMessageText());
    }

    @Test
    void parseHeartbeatEvent() throws Exception {
        String json = "{\"event\":\"heartbeat\",\"data\":{}}";
        StreamEvent event = mapper.readValue(json, StreamEvent.class);
        assertTrue(event.isHeartbeat());
        assertNull(event.getMessageText());
    }

    @Test
    void parseErrorEvent() throws Exception {
        String json = "{\"event\":\"error\",\"data\":{\"error\":\"something broke\",\"type\":\"test\",\"persisted\":true}}";
        StreamEvent event = mapper.readValue(json, StreamEvent.class);
        assertTrue(event.isError());
        assertEquals("something broke", event.getErrorMessage());
        assertEquals("test", event.getErrorType());
    }

    @Test
    void errorTypeReadsMachineCodeAndIsNullWhenAbsent() throws Exception {
        StreamEvent license = mapper.readValue(
                "{\"event\":\"error\",\"data\":{\"error\":\"产品服务授权已到期，请联系厂商购买授权\",\"type\":\"license_expired\",\"persisted\":false}}",
                StreamEvent.class);
        assertEquals("license_expired", license.getErrorType());
        assertNull(mapper.readValue("{\"event\":\"error\",\"data\":{\"error\":\"x\"}}", StreamEvent.class).getErrorType());
        assertNull(new StreamEvent("error", null).getErrorType());
    }

    @Test
    void parseCloseEvent() throws Exception {
        String json = "{\"event\":\"close\",\"data\":{}}";
        StreamEvent event = mapper.readValue(json, StreamEvent.class);
        assertTrue(event.isClose());
    }

    @Test
    void parseCustomEvent() throws Exception {
        String json = "{\"event\":\"custom\",\"data\":{\"type\":\"tool_call\"}}";
        StreamEvent event = mapper.readValue(json, StreamEvent.class);
        assertTrue(event.isCustom());
        assertEquals("tool_call", event.getData().get("type").asText());
    }

    @Test
    void legacyTextAndContentAreNotMessageChunks() throws Exception {
        String json = "{\"event\":\"message\",\"data\":{\"text\":\"old\",\"content\":\"older\"}}";
        StreamEvent event = mapper.readValue(json, StreamEvent.class);
        assertNull(event.getMessageText());
    }

    @Test
    void messageTextNullWhenNoChunk() throws Exception {
        String json = "{\"event\":\"message\",\"data\":{\"other\":\"value\"}}";
        StreamEvent event = mapper.readValue(json, StreamEvent.class);
        assertNull(event.getMessageText());
    }

    @Test
    void identifiesAllProtocolEvents() throws Exception {
        assertTrue(mapper.readValue("{\"event\":\"bytes\",\"data\":{}}", StreamEvent.class).isBytes());
        assertTrue(mapper.readValue("{\"event\":\"tool_call\",\"data\":{}}", StreamEvent.class).isToolCall());
        assertTrue(mapper.readValue("{\"event\":\"file_written\",\"data\":{}}", StreamEvent.class).isFileWritten());
        assertTrue(mapper.readValue("{\"event\":\"client_tool\",\"data\":{}}", StreamEvent.class).isClientTool());
        assertTrue(mapper.readValue("{\"event\":\"mcp_tool\",\"data\":{}}", StreamEvent.class).isMcpTool());
        assertTrue(mapper.readValue("{\"event\":\"built_in\",\"data\":{}}", StreamEvent.class).isBuiltIn());
    }

    @Test
    void nullDataHandledGracefully() {
        StreamEvent event = new StreamEvent("message", null);
        assertNull(event.getMessageText());
        assertTrue(event.isMessage());
    }

    // ---- TS-B: tool-suspend checkpoint / tool_call_status / agent_loop_waiting ----
    // Payloads mirror the backend publishers verbatim:
    //   checkpoint.py::_publish_checkpoint_created_event
    //   events.py::publish_agent_loop_tool_call_status
    //   process.py::_waiting_events (agent_loop_waiting)

    private static final String TOOL_SUSPEND_CHECKPOINT_JSON =
            "{\"event\":\"message\",\"data\":{\"name\":\"agent_loop_checkpoint_created\","
                    + "\"session_id\":\"s-1\",\"run_id\":\"r-1\",\"flow_id\":\"f-1\","
                    + "\"checkpoint_id\":\"cp-1\",\"checkpoint_status\":\"waiting\","
                    + "\"pause_reason\":\"tool_suspend\",\"requires_user_resume\":false}}";

    private static final String USER_PAUSE_CHECKPOINT_JSON =
            "{\"event\":\"message\",\"data\":{\"name\":\"agent_loop_checkpoint_created\","
                    + "\"session_id\":\"s-1\",\"run_id\":\"r-1\",\"flow_id\":\"f-1\","
                    + "\"checkpoint_id\":\"cp-2\",\"checkpoint_status\":\"paused\","
                    + "\"pause_reason\":\"user\",\"requires_user_resume\":true}}";

    @Test
    void toolSuspendCheckpointIsRecognizedAndNotUserPause() throws Exception {
        StreamEvent event = mapper.readValue(TOOL_SUSPEND_CHECKPOINT_JSON, StreamEvent.class);
        assertTrue(event.isCheckpointCreated());
        assertTrue(event.isToolSuspendCheckpoint());
        assertFalse(event.isUserPauseCheckpoint());
        assertEquals("waiting", event.getCheckpointStatus());
        assertEquals("tool_suspend", event.getPauseReason());
        assertEquals("cp-1", event.getCheckpointId());
    }

    @Test
    void userPauseCheckpointSemanticsUnchanged() throws Exception {
        StreamEvent event = mapper.readValue(USER_PAUSE_CHECKPOINT_JSON, StreamEvent.class);
        assertTrue(event.isUserPauseCheckpoint());
        assertFalse(event.isToolSuspendCheckpoint());
        assertEquals("paused", event.getCheckpointStatus());
        assertEquals("user", event.getPauseReason());
    }

    @Test
    void networkCheckpointIsNeitherUserPauseNorToolSuspend() throws Exception {
        StreamEvent event = mapper.readValue(
                "{\"event\":\"message\",\"data\":{\"name\":\"agent_loop_checkpoint_created\","
                        + "\"checkpoint_id\":\"cp-3\",\"checkpoint_status\":\"ready\","
                        + "\"pause_reason\":\"network\",\"requires_user_resume\":false}}",
                StreamEvent.class);
        assertFalse(event.isUserPauseCheckpoint());
        assertFalse(event.isToolSuspendCheckpoint());
        assertEquals("network", event.getPauseReason());
    }

    @Test
    void plainChunkIsNotAnyNamedEvent() throws Exception {
        StreamEvent event = mapper.readValue(
                "{\"event\":\"message\",\"data\":{\"chunk\":\"hi\"}}", StreamEvent.class);
        assertFalse(event.isCheckpointCreated());
        assertFalse(event.isToolSuspendCheckpoint());
        assertFalse(event.isToolCallStatus());
        assertFalse(event.isAgentLoopWaiting());
        assertNull(event.getCheckpointStatus());
        assertNull(event.getPauseReason());
        assertNull(event.getCheckpointId());
        assertNull(event.getToolCall());
    }

    @Test
    void splitAssistantMessageMatchesBackendPayloadFieldByField() throws Exception {
        // Backend processing/process.py emits event="message" with data.split_assistant_message=true
        // (plus optional message_id/next_message_id/citation_refs/watermark) to delimit segments.
        StreamEvent event = mapper.readValue(
                "{\"event\":\"message\",\"data\":{\"split_assistant_message\":true,"
                        + "\"message_id\":\"m-1\",\"next_message_id\":\"m-2\"}}",
                StreamEvent.class);
        assertTrue(event.isMessage());
        assertTrue(event.isSplitAssistantMessage());
        // A split is a segment delimiter, not a checkpoint/named event.
        assertFalse(event.isCheckpointCreated());
        assertFalse(event.isUserPauseCheckpoint());
        assertFalse(event.isToolSuspendCheckpoint());
        assertFalse(event.isNetworkFreezeRequested());
    }

    @Test
    void splitAssistantMessageIsFalseForNonSplitForms() throws Exception {
        // Missing flag, explicit false, non-boolean, and non-message events are all not splits.
        assertFalse(mapper.readValue("{\"event\":\"message\",\"data\":{\"chunk\":\"hi\"}}",
                StreamEvent.class).isSplitAssistantMessage());
        assertFalse(mapper.readValue("{\"event\":\"message\",\"data\":{\"split_assistant_message\":false}}",
                StreamEvent.class).isSplitAssistantMessage());
        assertFalse(mapper.readValue("{\"event\":\"message\",\"data\":{\"split_assistant_message\":\"true\"}}",
                StreamEvent.class).isSplitAssistantMessage());
        assertFalse(mapper.readValue("{\"event\":\"custom\",\"data\":{\"split_assistant_message\":true}}",
                StreamEvent.class).isSplitAssistantMessage());
        assertFalse(new StreamEvent("message", null).isSplitAssistantMessage());
    }

    @Test
    void toolCallStatusEventExposesToolCallObject() throws Exception {
        StreamEvent event = mapper.readValue(
                "{\"event\":\"message\",\"data\":{\"name\":\"tool_call_status\",\"run_id\":\"r-1\","
                        + "\"execution_attempt_id\":\"a-1\",\"tool_call\":{\"call_id\":\"c-1\","
                        + "\"status\":\"waiting\",\"tool_name\":\"approve_me\"}}}",
                StreamEvent.class);
        assertTrue(event.isToolCallStatus());
        assertFalse(event.isCheckpointCreated());
        assertNotNull(event.getToolCall());
        assertEquals("c-1", event.getToolCall().get("call_id").asText());
        assertEquals("waiting", event.getToolCall().get("status").asText());
    }

    @Test
    void agentLoopWaitingEventIsRecognized() throws Exception {
        StreamEvent event = mapper.readValue(
                "{\"event\":\"message\",\"data\":{\"name\":\"agent_loop_waiting\",\"run_id\":\"r-1\","
                        + "\"checkpoint_id\":\"cp-1\",\"run_status\":\"waiting\","
                        + "\"waiting_call_ids\":[\"c-1\"],\"uncertain_call_ids\":[]}}",
                StreamEvent.class);
        assertTrue(event.isAgentLoopWaiting());
        assertFalse(event.isToolSuspendCheckpoint());
        assertEquals("cp-1", event.getCheckpointId());
    }

    @Test
    void namedEventsRequireMessageEventType() throws Exception {
        // Same data.name under a different event type must not match.
        StreamEvent event = mapper.readValue(
                "{\"event\":\"custom\",\"data\":{\"name\":\"agent_loop_checkpoint_created\","
                        + "\"pause_reason\":\"tool_suspend\"}}",
                StreamEvent.class);
        assertFalse(event.isCheckpointCreated());
        assertFalse(event.isToolSuspendCheckpoint());
    }

    @Test
    void nullDataNamedHelpersAreSafe() {
        StreamEvent event = new StreamEvent("message", null);
        assertFalse(event.isCheckpointCreated());
        assertFalse(event.isToolSuspendCheckpoint());
        assertFalse(event.isToolCallStatus());
        assertFalse(event.isAgentLoopWaiting());
        assertNull(event.getCheckpointStatus());
        assertNull(event.getToolCall());
    }

    // ---- GS-A: server-initiated network freeze (graceful shutdown) ----
    // Payload mirrors the backend publisher verbatim:
    //   services/agent_loop/control.py::_publish_network_freeze_event

    private static final String NETWORK_FREEZE_REQUESTED_JSON =
            "{\"event\":\"message\",\"data\":{\"name\":\"agent_loop_network_freeze_requested\","
                    + "\"session_id\":\"s-1\",\"run_id\":\"r-1\",\"execution_attempt_id\":\"a-1\","
                    + "\"run_status\":\"network_freezing\",\"pause_reason\":\"network\","
                    + "\"requires_user_resume\":false,\"retry_after\":1,"
                    + "\"checkpoint_id\":null,\"request_id\":null}}";

    private static final String NETWORK_RESUMABLE_CHECKPOINT_JSON =
            "{\"event\":\"message\",\"data\":{\"name\":\"agent_loop_checkpoint_created\","
                    + "\"session_id\":\"s-1\",\"run_id\":\"r-1\",\"checkpoint_id\":\"cp-n1\","
                    + "\"checkpoint_status\":\"ready\",\"pause_reason\":\"network\","
                    + "\"requires_user_resume\":false}}";

    @Test
    void networkFreezeRequestedMatchesBackendPayloadFieldByField() throws Exception {
        StreamEvent event = mapper.readValue(NETWORK_FREEZE_REQUESTED_JSON, StreamEvent.class);
        assertTrue(event.isMessage());
        assertTrue(event.isNetworkFreezeRequested());
        assertFalse(event.isCheckpointCreated());
        assertFalse(event.isUserPauseCheckpoint());
        assertFalse(event.isToolSuspendCheckpoint());
        assertEquals("network_freezing", event.getRunStatus());
        assertEquals("network", event.getPauseReason());
        assertEquals(1, event.getRetryAfterSeconds());
        // No error field: this is a recoverable freeze, never an error event.
        assertNull(event.getErrorMessage());
        assertFalse(event.isError());
    }

    @Test
    void networkFreezeCompatibilityFormsRecognized() throws Exception {
        // Electron isServerInitiatedNetworkFreeze parity: run_status/status/type/code forms.
        for (String field : new String[]{"run_status", "status", "type", "code"}) {
            StreamEvent event = mapper.readValue(
                    "{\"event\":\"message\",\"data\":{\"" + field + "\":\"network_freezing\"}}",
                    StreamEvent.class);
            assertTrue(event.isNetworkFreezeRequested(), field);
        }
    }

    @Test
    void userPauseIsNeverANetworkFreeze() throws Exception {
        assertFalse(mapper.readValue(USER_PAUSE_CHECKPOINT_JSON, StreamEvent.class)
                .isNetworkFreezeRequested());
        StreamEvent userWithFreezingStatus = mapper.readValue(
                "{\"event\":\"message\",\"data\":{\"run_status\":\"network_freezing\","
                        + "\"pause_reason\":\"user\"}}", StreamEvent.class);
        assertFalse(userWithFreezingStatus.isNetworkFreezeRequested());
        assertFalse(mapper.readValue(
                "{\"event\":\"custom\",\"data\":{\"name\":\"agent_loop_network_freeze_requested\"}}",
                StreamEvent.class).isNetworkFreezeRequested());
        assertFalse(new StreamEvent("message", null).isNetworkFreezeRequested());
    }

    @Test
    void networkResumableCheckpointRequiresExplicitFalse() throws Exception {
        StreamEvent event = mapper.readValue(NETWORK_RESUMABLE_CHECKPOINT_JSON, StreamEvent.class);
        assertTrue(event.isNetworkResumableCheckpoint());
        assertFalse(event.isUserPauseCheckpoint());
        assertFalse(event.isToolSuspendCheckpoint());
        assertEquals("cp-n1", event.getCheckpointId());
        // Missing requires_user_resume stays conservative (Electron strict === false parity).
        assertFalse(mapper.readValue(
                "{\"event\":\"message\",\"data\":{\"name\":\"agent_loop_checkpoint_created\","
                        + "\"pause_reason\":\"network\"}}", StreamEvent.class)
                .isNetworkResumableCheckpoint());
        // requires_user_resume=true is a user-driven pause, never auto-resumable.
        assertFalse(mapper.readValue(
                "{\"event\":\"message\",\"data\":{\"name\":\"agent_loop_checkpoint_created\","
                        + "\"pause_reason\":\"network\",\"requires_user_resume\":true}}",
                StreamEvent.class).isNetworkResumableCheckpoint());
        // Other pause reasons never match.
        assertFalse(mapper.readValue(TOOL_SUSPEND_CHECKPOINT_JSON, StreamEvent.class)
                .isNetworkResumableCheckpoint());
        assertFalse(mapper.readValue(USER_PAUSE_CHECKPOINT_JSON, StreamEvent.class)
                .isNetworkResumableCheckpoint());
    }

    @Test
    void retryAfterHintParsingIsConservative() throws Exception {
        assertEquals(1, mapper.readValue(NETWORK_FREEZE_REQUESTED_JSON, StreamEvent.class)
                .getRetryAfterSeconds());
        assertNull(mapper.readValue(NETWORK_RESUMABLE_CHECKPOINT_JSON, StreamEvent.class)
                .getRetryAfterSeconds());
        assertNull(mapper.readValue(
                "{\"event\":\"message\",\"data\":{\"retry_after\":\"1\"}}", StreamEvent.class)
                .getRetryAfterSeconds());
        assertNull(mapper.readValue(
                "{\"event\":\"message\",\"data\":{\"retry_after\":-1}}", StreamEvent.class)
                .getRetryAfterSeconds());
        assertNull(new StreamEvent("message", null).getRetryAfterSeconds());
    }
}
