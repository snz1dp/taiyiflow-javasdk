package io.taiyiflow.sdk.plugins.schedule;

/**
 * Trusted routing identity for schedule tasks (S-4).
 *
 * <p>The platform routes a schedule with a missing {@code client_type} to the user's desktop
 * client by default. A Java worker must therefore stamp its own collaboration identity onto
 * every create/update/list call, otherwise tasks are dispatched to the wrong executor.</p>
 *
 * <p>Per decision D2 of the schedule gap review: worker integrations inject the identity from
 * the collaboration handshake ({@code clientId}/{@code deviceId}); a plain TaiyiAgent without a
 * collaboration connection must supply an explicit route or creation is rejected — silently
 * falling back to the desktop default is forbidden.</p>
 *
 * @param clientType platform client type, e.g. {@code cli} / {@code desktop} / {@code server}
 * @param clientId   target client id (backend alias of {@code target_client_id})
 * @param deviceId   target device id (backend alias of {@code target_device_id})
 */
public record ScheduleRoute(String clientType, String clientId, String deviceId) {

    public ScheduleRoute {
        clientType = blankToNull(clientType);
        clientId = blankToNull(clientId);
        deviceId = blankToNull(deviceId);
    }

    /** Route of a collaboration worker connection (client-type {@code text} maps to {@code cli}). */
    public static ScheduleRoute worker(String clientId, String deviceId) {
        return new ScheduleRoute("cli", clientId, deviceId);
    }

    public boolean isComplete() {
        return clientType != null && (clientId != null || deviceId != null);
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }
}