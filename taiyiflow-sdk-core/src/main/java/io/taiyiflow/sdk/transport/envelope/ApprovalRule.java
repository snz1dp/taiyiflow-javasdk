package io.taiyiflow.sdk.transport.envelope;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * Countersign rule for a suspended tool call. Mirrors backend
 * {@code normalize_approval_rule} (services/mcp_tool/suspend.py):
 * mode is one of any/all/quorum; min is only used by quorum; reject_min defaults to 1.
 *
 * <p>Backend validation (client path rejects with 400 {@code invalid_approval_rule}):
 * all/quorum require at least one declared approver; min and reject_min must be
 * positive integers not exceeding the approver count.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public final class ApprovalRule {

    public static final String MODE_ANY = "any";
    public static final String MODE_ALL = "all";
    public static final String MODE_QUORUM = "quorum";

    @JsonProperty("mode")
    private final String mode;

    @JsonProperty("min")
    private final Integer min;

    @JsonProperty("reject_min")
    private final Integer rejectMin;

    private ApprovalRule(String mode, Integer min, Integer rejectMin) {
        this.mode = mode;
        this.min = min;
        this.rejectMin = rejectMin;
    }

    /** Any single approver decides; one rejection is final (backend default). */
    public static ApprovalRule any() {
        return new ApprovalRule(MODE_ANY, null, 1);
    }

    /** Every approver must approve; rejectMin rejections end the call. */
    public static ApprovalRule all(int rejectMin) {
        requirePositive(rejectMin, "rejectMin");
        return new ApprovalRule(MODE_ALL, null, rejectMin);
    }

    /** At least min approvals are required; rejectMin rejections end the call. */
    public static ApprovalRule quorum(int min, int rejectMin) {
        requirePositive(min, "min");
        requirePositive(rejectMin, "rejectMin");
        return new ApprovalRule(MODE_QUORUM, min, rejectMin);
    }

    private static void requirePositive(int value, String name) {
        if (value < 1) {
            throw new IllegalArgumentException(name + " must be a positive integer");
        }
    }

    public String getMode() {
        return mode;
    }

    public Integer getMin() {
        return min;
    }

    public Integer getRejectMin() {
        return rejectMin;
    }

    @Override
    public String toString() {
        return "ApprovalRule{mode='" + mode + "', min=" + min + ", rejectMin=" + rejectMin + "}";
    }
}