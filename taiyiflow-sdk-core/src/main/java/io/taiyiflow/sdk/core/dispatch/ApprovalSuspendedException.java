package io.taiyiflow.sdk.core.dispatch;

/**
 * Thrown by a permission hook when the approval is collected off-process (the desktop approval
 * panel); the dispatcher reports the call as suspended instead of failing it.
 */
public final class ApprovalSuspendedException extends Exception {
    private final String response;

    public ApprovalSuspendedException(String response) {
        super(response);
        this.response = response;
    }

    public String getResponse() {
        return response;
    }
}
