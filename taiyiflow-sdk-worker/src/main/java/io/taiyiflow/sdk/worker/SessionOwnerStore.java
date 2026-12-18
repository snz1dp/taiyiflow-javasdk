package io.taiyiflow.sdk.worker;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.taiyiflow.sdk.TaiyiAgent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Persists the session owner bindings ({@code "<flow_id>\0<session_id>"} to owner) in the state
 * directory, so a session resumed after a worker restart lands in its source user's shared
 * workspace again instead of a per-session directory. Without a state directory nothing is
 * written and the in-memory binding on the agent is the only one. Persistence is best effort:
 * a failed write is logged and never fails the task.
 */
final class SessionOwnerStore {
    static final String FILE_NAME = "session-owners.json";
    private static final Logger log = LoggerFactory.getLogger(SessionOwnerStore.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final TypeReference<Map<String, String>> ENTRIES = new TypeReference<>() { };

    private final Path file;
    private final Map<String, String> entries;

    SessionOwnerStore(Path stateDir) {
        this.file = stateDir == null ? null : stateDir.resolve(FILE_NAME).toAbsolutePath();
        this.entries = load();
    }

    boolean persists() {
        return file != null;
    }

    void save(String flowId, String sessionId, String owner) {
        if (file == null || sessionId == null || sessionId.isBlank() || owner == null || owner.isBlank()) {
            return;
        }
        synchronized (this) {
            entries.put(flowId + "\0" + sessionId, owner.trim());
            try {
                write();
            } catch (IOException exception) {
                log.warn("Unable to persist the session owner binding of session {} in {}",
                        sessionId, file, exception);
            }
        }
    }

    /** Rebinds the persisted owners of one flow on a freshly created agent. */
    void restore(TaiyiAgent agent, String flowId) {
        if (agent == null) {
            return;
        }
        String prefix = flowId + "\0";
        synchronized (this) {
            entries.forEach((key, owner) -> {
                if (key.startsWith(prefix)) {
                    agent.bindSessionOwner(flowId, key.substring(prefix.length()), owner);
                }
            });
        }
    }

    private Map<String, String> load() {
        Map<String, String> loaded = new LinkedHashMap<>();
        if (file == null || !Files.isRegularFile(file)) {
            return loaded;
        }
        try {
            Map<String, String> persisted = JSON.readValue(file.toFile(), ENTRIES);
            if (persisted != null) {
                loaded.putAll(persisted);
            }
        } catch (IOException exception) {
            log.warn("Ignoring unreadable session owner bindings in {}", file, exception);
        }
        return loaded;
    }

    private void write() throws IOException {
        Path parent = file.getParent();
        Files.createDirectories(parent);
        Path temporary = Files.createTempFile(parent, FILE_NAME, ".tmp");
        boolean moved = false;
        try {
            JSON.writeValue(temporary.toFile(), entries);
            try {
                Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException exception) {
                Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
            }
            moved = true;
        } finally {
            if (!moved) {
                Files.deleteIfExists(temporary);
            }
        }
    }
}
