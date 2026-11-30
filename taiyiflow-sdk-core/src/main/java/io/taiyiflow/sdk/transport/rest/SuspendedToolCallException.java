package io.taiyiflow.sdk.transport.rest;

/**
 * Structured error from the suspended tool call APIs. The backend returns
 * {@code {"detail":{"code","message"}}} (FastAPI HTTPException with dict detail);
 * this exception exposes the machine-readable code and HTTP status so callers can
 * discriminate e.g. 403 tool_call_forbidden, 401 result_token_invalid,
 * 409 approval_vote_required without matching localized message text.
 *
 * <p>Messages come from the platform and never contain credentials; the SDK does
 * not append request bodies or tokens to the exception text.
 */
public class SuspendedToolCallException extends RuntimeException {

    private final String code;
    private final int httpStatus;

    public SuspendedToolCallException(String code, String message, int httpStatus) {
        super(message == null || message.isBlank()
                ? "Suspended tool call error " + httpStatus + (code == null ? "" : " (" + code + ")")
                : message);
        this.code = code;
        this.httpStatus = httpStatus;
    }

    /** Backend error code (e.g. tool_call_forbidden); null when the body carried no code. */
    public String getCode() {
        return code;
    }

    public int getHttpStatus() {
        return httpStatus;
    }

    /**
     * Translate a RestClient.RestException into a structured suspended-call error.
     * Only the machine-readable code and HTTP status are carried over; the server
     * message text is deliberately dropped because it may echo sensitive values
     * (e.g. a wrong result token). Non-structured bodies keep a null code.
     */
    public static SuspendedToolCallException from(RestClient.RestException rest) {
        return new SuspendedToolCallException(rest.getDetailCode(), null, rest.getStatusCode());
    }
}