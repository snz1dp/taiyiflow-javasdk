package io.taiyiflow.sdk.worker;

import com.fasterxml.jackson.databind.JsonNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * PN-D: in-memory registry of todos this worker dispatched as the source side
 * ({@code DigitalWorker.dispatchTodo}). Consumed by {@link TaskResultReconciler} tier b:
 * a task_result notification for a dispatched todo updates the local terminal cache.
 *
 * <p>Constraint 10: memory-only minimal execution state — the platform stays authoritative
 * for results; nothing here is persisted or replayed after restart. Bounded LRU so a
 * long-lived worker cannot accumulate unbounded entries.
 */
final class TodoDispatchRegistry {
    private static final Logger log = LoggerFactory.getLogger(TodoDispatchRegistry.class);
    private static final int CAPACITY = 1000;

    /** Minimal dispatch record: identity + last observed platform terminal status. */
    static final class Entry {
        final String taskId;
        final String targetPrincipalId;
        volatile String terminalStatus;

        Entry(String taskId, String targetPrincipalId) {
            this.taskId = taskId;
            this.targetPrincipalId = targetPrincipalId;
        }
    }

    private final Map<String, Entry> entries = Collections.synchronizedMap(
            new LinkedHashMap<>(64, 0.75f, false) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Entry> eldest) {
                    return size() > CAPACITY;
                }
            });

    void register(String taskId, String targetPrincipalId) {
        if (taskId == null || taskId.isBlank()) {
            return;
        }
        entries.put(taskId, new Entry(taskId, targetPrincipalId));
    }

    Entry get(String taskId) {
        return taskId == null ? null : entries.get(taskId);
    }

    /**
     * Tier b terminal update from a task_result notification. Read-only towards the platform:
     * only the local cache is written. Returns true when the entry existed and was updated
     * (first terminal observation for this task+status).
     */
    boolean recordTerminal(String taskId, String status) {
        Entry entry = get(taskId);
        if (entry == null) {
            return false;
        }
        synchronized (entry) {
            if (status != null && status.equals(entry.terminalStatus)) {
                return false;
            }
            entry.terminalStatus = status;
        }
        log.debug("Dispatched todo {} reached platform terminal status {}", taskId, status);
        return true;
    }
}