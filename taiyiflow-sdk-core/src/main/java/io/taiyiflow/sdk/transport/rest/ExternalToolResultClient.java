package io.taiyiflow.sdk.transport.rest;

import com.fasterxml.jackson.databind.JsonNode;

import java.time.Duration;
import java.util.Map;
import java.util.function.Supplier;

/**
 * External-system channel for submitting final results of suspended tool calls:
 * POST /api/v1/external/agent-loop/tool-results. The backend accepts either
 * <ul>
 *   <li>a per-suspension result token in the {@code X-Taiyi-Result-Token} header
 *       (compared against the sha256 recorded at suspend time), or</li>
 *   <li>a service-account Bearer plus the gateway-injected {@code x-app-id}
 *       (app_code must equal the account username and the app must be enabled;
 *       only flows owned by that app may be handled).</li>
 * </ul>
 *
 * <p>Production access goes through the gateway's backend JWT route registered in
 * the backend BUILD.yaml ({@code jwt: /taiyi/backend/api}, strip-path to {@code /api}),
 * so every request — including the result-token channel — must carry a gateway JWT
 * in {@code Authorization: Bearer} to pass the gateway jwtauth plugin. The backend
 * external endpoint ignores that identity when {@code X-Taiyi-Result-Token} is present
 * (result-token branch wins in {@code _resolve_authorizer}); the JWT is transport-level
 * auth only. The result token itself is a one-shot secret passed per call — it never
 * enters the shared credential supplier, logs, exception text or workspace.
 * Request/response models are shared with {@link SuspendedToolCallClient}
 * (decision D3: independent clients, shared Submit models).
 */
public class ExternalToolResultClient {

    /** Backend constant X_TAIYI_RESULT_TOKEN_HEADER (utils/constants.py). */
    public static final String RESULT_TOKEN_HEADER = "X-Taiyi-Result-Token";

    private static final String SUBMIT_PATH = "/api/v1/external/agent-loop/tool-results";

    private final String baseUrl;
    private final Supplier<String> credentialSupplier;
    private final Duration requestTimeout;

    public ExternalToolResultClient(String baseUrl, Supplier<String> credentialSupplier,
                                    Duration requestTimeout) {
        this.baseUrl = baseUrl == null ? "" : baseUrl.replaceAll("/+$", "");
        this.credentialSupplier = credentialSupplier;
        this.requestTimeout = requestTimeout == null ? Duration.ofSeconds(30) : requestTimeout;
    }

    /**
     * Submit with the tool provider's result token. The token travels only in the
     * per-request header; a wrong token yields 401 result_token_invalid.
     *
     * <p>The configured credential supplier provides the gateway JWT for the backend
     * JWT route (BUILD.yaml {@code jwt: /taiyi/backend/api}); it is transport-level
     * auth and is ignored by the backend when the result-token header is present.
     * Without a configured credential this fails fast — anonymous requests are
     * rejected by the gateway jwtauth plugin before reaching the backend.
     */
    public SubmitResult submitWithResultToken(SubmitRequest request, String resultToken) throws Exception {
        if (resultToken == null || resultToken.isBlank()) {
            throw new IllegalArgumentException("resultToken is required");
        }
        JsonNode body = validatedBody(request);
        String credential = credentialSupplier == null ? null : credentialSupplier.get();
        if (credential == null || credential.isBlank()) {
            throw new IllegalStateException("Gateway JWT credential is not configured");
        }
        RestClient authenticated = new RestClient(baseUrl, credential, requestTimeout);
        try {
            JsonNode response = authenticated.post(SUBMIT_PATH, body, Map.of(RESULT_TOKEN_HEADER, resultToken));
            return SubmitResult.from(response);
        } catch (RestClient.RestException rest) {
            throw SuspendedToolCallException.from(rest);
        }
    }

    /**
     * Submit as a service account: the configured credential supplier provides the
     * service-account Bearer and the gateway injects x-app-id. Without a configured
     * credential this fails fast; without a valid gateway identity the backend
     * answers 401 (服务账号或结果令牌无效).
     */
    public SubmitResult submitAsServiceAccount(SubmitRequest request) throws Exception {
        JsonNode body = validatedBody(request);
        String credential = credentialSupplier == null ? null : credentialSupplier.get();
        if (credential == null || credential.isBlank()) {
            throw new IllegalStateException("Service-account credential is not configured");
        }
        RestClient authenticated = new RestClient(baseUrl, credential, requestTimeout);
        try {
            JsonNode response = authenticated.post(SUBMIT_PATH, body);
            return SubmitResult.from(response);
        } catch (RestClient.RestException rest) {
            throw SuspendedToolCallException.from(rest);
        }
    }

    private static JsonNode validatedBody(SubmitRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("request is required");
        }
        return request.toNode();
    }

    @Override
    public String toString() {
        // Never expose credentials or tokens.
        return "ExternalToolResultClient{path='" + SUBMIT_PATH + "'}";
    }
}