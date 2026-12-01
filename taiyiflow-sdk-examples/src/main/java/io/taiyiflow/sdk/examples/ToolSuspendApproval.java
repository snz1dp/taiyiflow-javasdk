package io.taiyiflow.sdk.examples;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.taiyiflow.sdk.AgentSession;
import io.taiyiflow.sdk.TaiyiAgent;
import io.taiyiflow.sdk.core.state.SessionState;
import io.taiyiflow.sdk.hooks.StreamHook;
import io.taiyiflow.sdk.hooks.ToolExecutionHook;
import io.taiyiflow.sdk.transport.envelope.ApprovalRule;
import io.taiyiflow.sdk.transport.envelope.SuspendMetadata;
import io.taiyiflow.sdk.transport.envelope.ToolCall;
import io.taiyiflow.sdk.transport.envelope.ToolResult;
import io.taiyiflow.sdk.transport.envelope.ToolSuspendPayload;
import io.taiyiflow.sdk.transport.rest.DecisionResult;
import io.taiyiflow.sdk.transport.rest.SubmitItem;
import io.taiyiflow.sdk.transport.rest.SubmitRequest;
import io.taiyiflow.sdk.transport.rest.SubmitResult;
import io.taiyiflow.sdk.transport.rest.SuspendedToolCall;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Example: tool suspend + external approval (TS-E).
 *
 * <p>Full chain: a takeover declares the tool call SUSPEND (correlation_id + result_token +
 * approvers + quorum rule) → the platform freezes the run at a tool_suspend checkpoint and the
 * session lands in WAITING (not DONE) → an external system backfills the final result with
 * {@code ExternalToolResultClient.submitWithResultToken} → the checkpoint becomes ready →
 * {@code session.resume()} discovers it and the run completes (DONE).
 *
 * <p>The result token is a one-shot secret handed to the external system out-of-band; it is
 * never printed. In a real deployment the backfill happens in another process — here the same
 * JVM simulates it after the freeze. The countersign vote channel is demonstrated by
 * {@link #approveByVote} (all/quorum calls reject direct backfill with approval_vote_required).
 *
 * <p>Environment: TAIYIFLOW_BASE_URL / TAIYIFLOW_API_KEY / TAIYIFLOW_FLOW_ID. The flow must
 * dispatch the {@code request_external_approval} tool (registered below as a client tool via
 * takeover); the prompt asks the model to call it.
 *
 * <p>External backfill credential: production backfill goes through the gateway backend JWT
 * route (BUILD.yaml {@code jwt: /taiyi/backend/api}), which the composer SSO accessToken
 * cannot pass. Set TAIYIFLOW_EXTERNAL_JWT to a gateway JWT (or service-account Bearer); it is
 * wired via {@code Builder.externalCredential} and used only by {@code externalToolResults()}.
 * Without it the example falls back to the agent credential — fine for direct-backend
 * development, but the gateway will reject it in production.
 *
 * <p>Service-channel address: {@code externalToolResults()} targets the service base URL,
 * derived from TAIYIFLOW_BASE_URL by replacing a trailing {@code /taiyi/composer} with
 * {@code /taiyi/backend}. Override with TAIYIFLOW_SERVICE_BASE_URL when the gateway prefix
 * differs or the service channel lives on another origin.
 */
public class ToolSuspendApproval {

    static final String TOOL_NAME = "request_external_approval";

    /** Provider-side handoff of the per-suspension secret (never logged). */
    static final AtomicReference<String> RESULT_TOKEN = new AtomicReference<>();
    static final AtomicReference<String> CORRELATION_ID = new AtomicReference<>();

    public static void main(String[] args) throws Exception {
        String baseUrl = System.getenv("TAIYIFLOW_BASE_URL");
        String apiKey = System.getenv("TAIYIFLOW_API_KEY");
        String flowId = System.getenv("TAIYIFLOW_FLOW_ID");

        TaiyiAgent agent = createAgent(baseUrl, apiKey, flowId);
        try {
            AgentSession session = agent.newSession();
            session.onStream(new StreamHook() {
                @Override
                public void onChunk(String sessionId, String chunk) {
                    System.out.print(chunk);
                }
            });

            session.chat("请调用 request_external_approval 工具为本次发布申请外部审批，"
                    + "申请理由为 production-release，然后等待审批结果。");
            session.await();
            if (session.getState() != SessionState.WAITING) {
                throw new IllegalStateException("Expected WAITING after suspend, got " + session.getState());
            }
            System.out.println("\n--- Suspended: session is WAITING for the external result ---");

            // Simulate the external system: backfill by correlation_id with the result token.
            // submission_id is the idempotency key — reuse it when retrying the same submission.
            ObjectNode finalResult = JsonNodeFactory.instance.objectNode()
                    .put("approved", true)
                    .put("approver", "external-system");
            SubmitRequest request = new SubmitRequest(
                    "release-approval-" + UUID.randomUUID(),
                    List.of(SubmitItem.byCorrelationId(CORRELATION_ID.get(), true, finalResult, null)));
            SubmitResult submitted = agent.externalToolResults()
                    .submitWithResultToken(request, RESULT_TOKEN.get());
            System.out.println("--- External result submitted: status=" + submitted.status()
                    + " ready=" + submitted.ready() + " ---");

            if (submitted.ready()) {
                // The checkpoint is ready; discover and resume it (agent form). A DigitalWorker
                // instead receives the platform resume notification over the collaboration WS.
                session.resume();
                if (!session.await(Duration.ofMinutes(3))) {
                    throw new IllegalStateException("Resume did not finish in time");
                }
                System.out.println("\n--- Resumed and completed: " + session.getState() + " ---");
            }
        } finally {
            agent.shutdown();
        }
    }

    static TaiyiAgent createAgent(String baseUrl, String apiKey, String flowId) {
        TaiyiAgent.Builder builder = TaiyiAgent.builder()
                .baseUrl(baseUrl)
                .apiKey(apiKey)
                .flowId(flowId);
        // Service-channel address for external backfill; unset = derive from baseUrl
        // (trailing /taiyi/composer → /taiyi/backend).
        String serviceBaseUrl = System.getenv("TAIYIFLOW_SERVICE_BASE_URL");
        if (serviceBaseUrl != null && !serviceBaseUrl.isBlank()) {
            builder.serviceBaseUrl(serviceBaseUrl);
        }
        // Dedicated gateway JWT for external backfill (backend JWT route); the agent's
        // own SSO credential cannot pass the gateway jwtauth plugin on that route.
        String externalJwt = System.getenv("TAIYIFLOW_EXTERNAL_JWT");
        if (externalJwt != null && !externalJwt.isBlank()) {
            builder.externalCredential(() -> externalJwt);
        }
        return builder
                .onToolExecution(new ToolExecutionHook() {
                    @Override
                    public ToolResult takeover(String sessionId, ToolCall toolCall) {
                        if (!TOOL_NAME.equals(toolCall.getName())) {
                            return null; // Let other tools run normally.
                        }
                        String correlationId = "approval-" + UUID.randomUUID();
                        String resultToken = UUID.randomUUID().toString().replace("-", "");
                        CORRELATION_ID.set(correlationId);
                        RESULT_TOKEN.set(resultToken);
                        // Hand the token to the external system out-of-band here (not shown).
                        return ToolResult.suspend(toolCall.getId(), suspendPayload(correlationId, resultToken));
                    }
                })
                .build();
    }

    /** Suspend declaration: quorum countersign (2 of 3 approvers), 30-minute server-side deadline. */
    static ToolSuspendPayload suspendPayload(String correlationId, String resultToken) {
        SuspendMetadata metadata = SuspendMetadata.create()
                .correlationId(correlationId)
                .resultToken(resultToken)
                .approvers("approver-a", "approver-b", "approver-c")
                .approval(ApprovalRule.quorum(2, 1))
                .put("reason", "production-release");
        return metadata.toPayload("等待外部审批系统回填最终结果",
                OffsetDateTime.now().plusMinutes(30));
    }

    /**
     * Countersign vote channel (all/quorum mode): direct backfill is rejected with
     * approval_vote_required, so each approver votes instead. The call becomes ready once
     * the tally reaches the rule threshold; a rejection finalizes the call as failed.
     */
    static DecisionResult approveByVote(TaiyiAgent agent, String runId, String callId) throws Exception {
        return agent.suspendedToolCalls().castDecision(runId, callId, "approve", null, null);
    }

    /** Discover the calls the current user may handle (waiting checkpoints are not in listResumable). */
    static List<SuspendedToolCall> pendingApprovals(TaiyiAgent agent) throws Exception {
        return agent.suspendedToolCalls().listWaiting();
    }
}